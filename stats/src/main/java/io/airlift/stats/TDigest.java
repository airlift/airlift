/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.stats;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.primitives.Doubles;
import io.airlift.slice.SizeOf;
import io.airlift.slice.Slice;
import io.airlift.slice.SliceInput;
import io.airlift.slice.SliceOutput;
import io.airlift.slice.Slices;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static io.airlift.slice.SizeOf.SIZE_OF_BYTE;
import static io.airlift.slice.SizeOf.SIZE_OF_DOUBLE;
import static io.airlift.slice.SizeOf.SIZE_OF_LONG;
import static io.airlift.slice.SizeOf.instanceSize;
import static java.lang.Double.isFinite;
import static java.lang.Double.isInfinite;
import static java.lang.Double.isNaN;
import static java.lang.Double.longBitsToDouble;
import static java.util.Objects.requireNonNull;

/**
 * This class is NOT thread safe.
 */
public class TDigest
{
    public static final double DEFAULT_COMPRESSION = 100;

    private static final int FORMAT_TAG = 0;
    // Compact format: tag, flags, the header fields the flags do not make redundant, the centroid
    // count (LEB128 varint), the first mean as a raw double, then the remaining means as deltas of
    // their sortable-long encodings and the weights as integers (when all are integral) or raw
    // doubles. Deltas and integral weights are bit-packed in groups of eight: a byte with the group's
    // bit width (that of its widest value), then the eight values at that width, which is exactly
    // width bytes. A group's values are read with independent shifted whole-long loads.
    private static final int COMPACT_FORMAT_TAG = 1;
    // tag, flags, min, max, compression, totalWeight and a 5-byte count
    private static final int COMPACT_HEADER_MAX_SIZE = 2 * SIZE_OF_BYTE + 4 * SIZE_OF_DOUBLE + 5;
    // the section loops work on the backing array directly: a Slice accessor costs about as much as
    // the rest of the per-value work put together
    private static final VarHandle LONG_LITTLE_ENDIAN = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int GROUP = 8;
    // a value of width bits can be taken from one whole-long load at any bit offset within a byte
    private static final int MAX_SINGLE_LOAD_WIDTH = Long.SIZE - (Byte.SIZE - 1);
    private static final long[] WIDTH_MASKS = new long[Long.SIZE + 1];

    static {
        for (int width = 0; width < Long.SIZE; width++) {
            WIDTH_MASKS[width] = (1L << width) - 1;
        }
        WIDTH_MASKS[Long.SIZE] = -1L;
    }

    private static final int WEIGHTS_INTEGRAL_FLAG = 0x1;
    // compression == DEFAULT_COMPRESSION, so it is omitted
    private static final int DEFAULT_COMPRESSION_FLAG = 0x2;
    // min and max are bitwise equal to the first and last mean, so they are omitted
    private static final int MIN_MAX_FROM_MEANS_FLAG = 0x4;
    // totalWeight is bitwise equal to the sum of the weights, so it is omitted
    private static final int TOTAL_WEIGHT_FROM_WEIGHTS_FLAG = 0x8;
    // A flag this reader does not know may add or omit a section, so input carrying one is rejected
    // rather than decoded at the wrong offsets. Readers that are already deployed cannot be fixed.
    private static final int KNOWN_FLAGS = WEIGHTS_INTEGRAL_FLAG | DEFAULT_COMPRESSION_FLAG | MIN_MAX_FROM_MEANS_FLAG | TOTAL_WEIGHT_FROM_WEIGHTS_FLAG;
    private static final int T_DIGEST_SIZE = instanceSize(TDigest.class);
    private static final int INITIAL_CAPACITY = 1;
    private static final int FUDGE_FACTOR = 10;
    // mergeWith() buffers a digest that has at most this fraction of the centroids a compacted digest
    // may have. A larger one is a long sorted run, which is cheaper to merge in right away than to
    // sort later together with others: folding equally sized digests, buffering was faster up to
    // about 20 centroids each and slower from about 40.
    private static final int SMALL_DIGEST_DIVISOR = 10;

    private final int maxSize;
    private final double compression;

    double[] means;
    double[] weights;
    int centroidCount;
    double totalWeight;

    double min;
    double max;

    private boolean backwards;
    private boolean needsMerge;

    private double[] tempMeans;
    private double[] tempWeights;

    // Length of the ascending-sorted prefix of means[]. Every merge() leaves the whole array sorted,
    // and add()/mergeWith() only append beyond it, so the next merge can sort just the unsorted tail
    // and merge the two runs instead of re-sorting the entire buffer.
    private int sortedPrefixLength;

    public TDigest()
    {
        this(DEFAULT_COMPRESSION);
    }

    public TDigest(double compression)
    {
        this(compression,
                Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY,
                0,
                0,
                new double[INITIAL_CAPACITY],
                new double[INITIAL_CAPACITY],
                false,
                false,
                0);
    }

    private TDigest(
            double compression,
            double min,
            double max,
            double totalWeight,
            int centroidCount,
            double[] means,
            double[] weights,
            boolean needsMerge,
            boolean backwards,
            int sortedPrefixLength)
    {
        checkArgument(compression >= 10, "compression factor too small (< 10)");

        this.compression = compression;
        this.maxSize = (int) (6 * (internalCompressionFactor(compression) + FUDGE_FACTOR)); // 5 * size + size (for centroids + new values)
        this.totalWeight = totalWeight;
        this.min = min;
        this.max = max;
        this.centroidCount = centroidCount;
        this.means = requireNonNull(means, "means is null");
        this.weights = requireNonNull(weights, "weights is null");
        this.needsMerge = needsMerge;
        this.backwards = backwards;
        this.sortedPrefixLength = sortedPrefixLength;
    }

    public static TDigest copyOf(TDigest other)
    {
        return new TDigest(
                other.compression,
                other.min,
                other.max,
                other.totalWeight,
                other.centroidCount,
                Arrays.copyOf(other.means, other.centroidCount),
                Arrays.copyOf(other.weights, other.centroidCount),
                other.needsMerge,
                other.backwards,
                // means[0, sortedPrefixLength) is preserved by the copy, so the next merge can
                // re-sort only the tail rather than the whole array
                other.sortedPrefixLength);
    }

    public static TDigest deserialize(Slice serialized)
    {
        byte format = serialized.getByte(0);
        return switch (format) {
            case FORMAT_TAG -> {
                SliceInput input = serialized.getInput();
                input.skip(1);
                yield deserializeLegacy(input);
            }
            case COMPACT_FORMAT_TAG -> deserializeCompact(serialized);
            default -> throw new IllegalArgumentException("Invalid format: " + format);
        };
    }

    private static TDigest deserializeLegacy(SliceInput input)
    {
        double min = input.readDouble();
        double max = input.readDouble();
        double compression = input.readDouble();
        double totalWeight = input.readDouble();
        int centroidCount = input.readInt();

        double[] means = new double[centroidCount];
        for (int i = 0; i < centroidCount; i++) {
            means[i] = input.readDouble();
        }

        double[] weights = new double[centroidCount];
        for (int i = 0; i < centroidCount; i++) {
            weights[i] = input.readDouble();
        }

        return new TDigest(
                compression,
                min,
                max,
                totalWeight,
                centroidCount,
                means,
                weights,
                false,
                false,
                // serialize() merges before writing, so the deserialized centroids are fully sorted
                centroidCount);
    }

    private static TDigest deserializeCompact(Slice serialized)
    {
        int position = 1;
        int flags = serialized.getByte(position++) & 0xFF;
        checkArgument((flags & ~KNOWN_FLAGS) == 0, "Invalid format: unknown flags 0x%s", Integer.toHexString(flags));

        double min = 0;
        double max = 0;
        if ((flags & MIN_MAX_FROM_MEANS_FLAG) == 0) {
            min = serialized.getDouble(position);
            max = serialized.getDouble(position + SIZE_OF_DOUBLE);
            position += 2 * SIZE_OF_DOUBLE;
        }

        double compression = DEFAULT_COMPRESSION;
        if ((flags & DEFAULT_COMPRESSION_FLAG) == 0) {
            compression = serialized.getDouble(position);
            position += SIZE_OF_DOUBLE;
        }

        double totalWeight = 0;
        if ((flags & TOTAL_WEIGHT_FROM_WEIGHTS_FLAG) == 0) {
            totalWeight = serialized.getDouble(position);
            position += SIZE_OF_DOUBLE;
        }

        // LEB128 centroid count
        int centroidCount = 0;
        for (int shift = 0; ; shift += 7) {
            checkArgument(shift < Integer.SIZE, "Invalid centroid count");
            byte b = serialized.getByte(position++);
            centroidCount |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        // The fewest bytes the count can take: the first mean, a width byte per group of eight deltas
        // (equal means need no data bytes), and for the weights either a width byte plus at least one
        // byte of bits per group (weights are positive) or eight bytes each. Computed in long: a
        // corrupt count can be anything up to Integer.MAX_VALUE.
        long minimumSize = 0;
        if (centroidCount > 0) {
            long weightGroups = ((long) centroidCount + GROUP - 1) / GROUP;
            long deltaGroups = ((long) centroidCount - 1 + GROUP - 1) / GROUP;
            long weightsSize = (flags & WEIGHTS_INTEGRAL_FLAG) != 0 ? 2 * weightGroups : (long) SIZE_OF_DOUBLE * centroidCount;
            minimumSize = SIZE_OF_DOUBLE + deltaGroups + weightsSize;
        }
        checkArgument(centroidCount >= 0 && minimumSize <= serialized.length() - position, "Invalid centroid count: %s", centroidCount);

        byte[] array = serialized.byteArray();
        int offset = serialized.byteArrayOffset();

        double[] means = new double[centroidCount];
        if (centroidCount > 0) {
            means[0] = serialized.getDouble(position);
            position += SIZE_OF_DOUBLE;
            position = readMeans(array, offset + position, means) - offset;
        }

        double[] weights = new double[centroidCount];
        if ((flags & WEIGHTS_INTEGRAL_FLAG) != 0) {
            position = readWeights(array, offset + position, weights) - offset;
        }
        else {
            for (int i = 0; i < centroidCount; i++) {
                weights[i] = serialized.getDouble(position);
                position += SIZE_OF_DOUBLE;
            }
        }

        // whole-long loads may run past the end of a sliced view, so reads past it are caught here
        checkArgument(position <= serialized.length(), "Invalid format: truncated input");

        if ((flags & MIN_MAX_FROM_MEANS_FLAG) != 0) {
            checkArgument(centroidCount > 0, "Invalid format: min/max omitted for an empty digest");
            min = means[0];
            max = means[centroidCount - 1];
        }
        if ((flags & TOTAL_WEIGHT_FROM_WEIGHTS_FLAG) != 0) {
            totalWeight = sum(weights, centroidCount);
        }

        return new TDigest(
                compression,
                min,
                max,
                totalWeight,
                centroidCount,
                means,
                weights,
                false,
                false,
                // serialize() merges before writing, so the deserialized centroids are fully sorted
                centroidCount);
    }

    // The remaining means were written as non-negative deltas of their sortable-long encodings.
    // The section loops work on the backing array directly rather than through Slice accessors.
    private static int readMeans(byte[] bytes, int position, double[] means)
    {
        int count = means.length - 1;
        long previous = doubleToSortableLongBits(means[0]);
        for (int i = 0; i < count; i += GROUP) {
            int size = Math.min(GROUP, count - i);
            int width = bytes[position++];
            checkArgument(width >= 0 && width <= Long.SIZE, "Invalid format: bad bit width");
            if (size == GROUP && width <= MAX_SINGLE_LOAD_WIDTH && position + width + SIZE_OF_LONG <= bytes.length) {
                long mask = WIDTH_MASKS[width];
                for (int k = 0; k < GROUP; k++) {
                    previous += unpack(bytes, position, k * width, mask);
                    means[i + k + 1] = longBitsToDouble(sortableLongToDoubleBits(previous));
                }
            }
            else {
                for (int k = 0; k < size; k++) {
                    previous += unpackSlow(bytes, position, k * width, width);
                    means[i + k + 1] = longBitsToDouble(sortableLongToDoubleBits(previous));
                }
            }
            position += (size * width + Byte.SIZE - 1) >>> 3;
        }
        return position;
    }

    private static int readWeights(byte[] bytes, int position, double[] weights)
    {
        int count = weights.length;
        for (int i = 0; i < count; i += GROUP) {
            int size = Math.min(GROUP, count - i);
            int width = bytes[position++];
            checkArgument(width >= 0 && width <= Long.SIZE, "Invalid format: bad bit width");
            if (size == GROUP && width <= MAX_SINGLE_LOAD_WIDTH && position + width + SIZE_OF_LONG <= bytes.length) {
                long mask = WIDTH_MASKS[width];
                for (int k = 0; k < GROUP; k++) {
                    weights[i + k] = unpack(bytes, position, k * width, mask);
                }
            }
            else {
                for (int k = 0; k < size; k++) {
                    weights[i + k] = unpackSlow(bytes, position, k * width, width);
                }
            }
            position += (size * width + Byte.SIZE - 1) >>> 3;
        }
        return position;
    }

    private static long unpack(byte[] bytes, int position, int bitOffset, long mask)
    {
        return ((long) LONG_LITTLE_ENDIAN.get(bytes, position + (bitOffset >>> 3)) >>> (bitOffset & 7)) & mask;
    }

    // for widths too wide for one load, or too close to the end of the array for a whole-long load
    private static long unpackSlow(byte[] bytes, int position, int bitOffset, int width)
    {
        int index = position + (bitOffset >>> 3);
        int shift = bitOffset & 7;
        int needed = (shift + width + Byte.SIZE - 1) >>> 3;
        long low = 0;
        for (int b = Math.min(needed, SIZE_OF_LONG) - 1; b >= 0; b--) {
            low = (low << 8) | (bytes[index + b] & 0xFF);
        }
        long value = low >>> shift;
        if (needed > SIZE_OF_LONG) {
            value |= (long) (bytes[index + SIZE_OF_LONG] & 0xFF) << (Long.SIZE - shift);
        }
        return value & WIDTH_MASKS[width];
    }

    public double getMin()
    {
        if (totalWeight == 0) {
            return Double.NaN;
        }
        return min;
    }

    public double getMax()
    {
        if (totalWeight == 0) {
            return Double.NaN;
        }
        return max;
    }

    public double getCount()
    {
        return totalWeight;
    }

    public void add(double value)
    {
        add(value, 1);
    }

    public void add(double value, double weight)
    {
        // Fast path: a finite value with a strictly positive weight is the common case and clears
        // this guard in a single combined branch. Anything else (NaN/±Infinity on either argument,
        // or a non-positive weight) falls into the slow path, which reproduces the specific message.
        // The weight must be validated before any state is mutated below: a zero or negative weight
        // would still increment centroidCount while leaving totalWeight non-positive, desyncing
        // getCount()/getMin()/valueAt() and corrupting later merges.
        if (!isFinite(value) || !isFinite(weight) || weight <= 0) {
            checkArgument(!isNaN(value), "value is NaN");
            checkArgument(!isNaN(weight), "weight is NaN");
            checkArgument(!isInfinite(value), "value must be finite");
            checkArgument(!isInfinite(weight), "weight must be finite");
            checkArgument(weight > 0, "weight must be positive: %s", weight);
        }

        if (centroidCount == means.length) {
            if (means.length < maxSize) {
                ensureCapacity(Math.min(Math.max(means.length * 2, INITIAL_CAPACITY), maxSize));
            }
            else {
                merge(internalCompressionFactor(compression));
                if (centroidCount >= means.length) {
                    throw new AssertionError("Invalid size estimation for T-Digest: " + Base64.getEncoder().encodeToString(serializeInternal().getBytes()));
                }
            }
        }

        means[centroidCount] = value;
        weights[centroidCount] = weight;
        centroidCount++;

        totalWeight += weight;
        if (value < min) {
            min = value;
        }
        if (value > max) {
            max = value;
        }

        needsMerge = true;
    }

    public void mergeWith(TDigest other)
    {
        if (centroidCount + other.centroidCount > means.length) {
            int compactedCapacity = compactedCapacity();
            if (other.centroidCount <= compactedCapacity / SMALL_DIGEST_DIVISOR && centroidCount + other.centroidCount <= compactedCapacity) {
                // A small digest is buffered the way add() buffers values: the arrays grow geometrically,
                // up to the room a compacted digest may take anyway, and are compacted once that is full.
                // Otherwise a digest whose arrays are exactly full, as after deserialize() or copyOf(),
                // would be compacted on every merge, however little is merged into it.
                ensureCapacity(Math.max(centroidCount + other.centroidCount, Math.min(means.length * 2, compactedCapacity)));
            }
            else {
                // first, try to compact the digests to make room. Skip a digest that is already
                // compacted: re-merging it frees no space and only allocates a fresh temp buffer.
                mergeIfNeeded(internalCompressionFactor(compression));
                other.mergeIfNeeded(internalCompressionFactor(compression));

                // but if that's not sufficient to fit all clusters, grow the arrays
                ensureCapacity(centroidCount + other.centroidCount);
            }
        }

        System.arraycopy(other.means, 0, means, centroidCount, other.centroidCount);
        System.arraycopy(other.weights, 0, weights, centroidCount, other.centroidCount);

        centroidCount += other.centroidCount;
        totalWeight += other.totalWeight;

        min = Math.min(min, other.min);
        max = Math.max(max, other.max);

        needsMerge = true;
    }

    /**
     * Merges {@code other} into this digest with every weight of {@code other} divided by
     * {@code divisor}, without modifying {@code other}'s centroids. Centroids whose scaled weight
     * falls below 1 are dropped, as in a decay rescale, but their weight is still
     * counted in the total weight.
     */
    public void mergeWith(TDigest other, double divisor)
    {
        if (divisor == 1) {
            mergeWith(other);
            return;
        }

        // only this digest is compacted to make room: other's centroids are left untouched
        if (centroidCount + other.centroidCount > means.length) {
            mergeIfNeeded(internalCompressionFactor(compression));
            ensureCapacity(centroidCount + other.centroidCount);
        }

        // read the source extent up front so merging a digest into itself does not iterate over its own appends
        int sourceCount = other.centroidCount;
        double scaledTotalWeight = other.totalWeight / divisor;
        for (int i = 0; i < sourceCount; i++) {
            double weight = other.weights[i] / divisor;
            if (weight < 1) {
                continue;
            }
            means[centroidCount] = other.means[i];
            weights[centroidCount] = weight;
            centroidCount++;
            min = Math.min(min, other.means[i]);
            max = Math.max(max, other.means[i]);
            needsMerge = true;
        }
        totalWeight += scaledTotalWeight;
    }

    /**
     * Releases unused capacity, shrinking this digest to its current set of centroids.
     *
     * <p>Pending additions are compressed, the centroid arrays are trimmed to the live centroid
     * count, and the transient merge buffers are released. This is intended for digests that are
     * done being fed (for example, cached or held in memory in large numbers): the bulk of the
     * insert headroom and all of the merge scratch are reclaimed. A subsequent {@link #add} or
     * {@link #mergeWith} simply re-grows the arrays on demand.
     */
    public void compact()
    {
        mergeIfNeeded(internalCompressionFactor(compression));

        // drop the insert headroom kept in means[]/weights[]
        if (means.length > centroidCount) {
            means = Arrays.copyOf(means, centroidCount);
            weights = Arrays.copyOf(weights, centroidCount);
        }

        // drop the transient merge scratch; ensureMergeBuffersCapacity() reallocates it if the digest is fed again
        tempMeans = null;
        tempWeights = null;
    }

    // scalar specialization of valuesAt() that avoids allocating the quantile and result arrays;
    // its edge checks and centroid walk mirror valuesAt() and must be kept in sync with it
    public double valueAt(double quantile)
    {
        if (quantile < 0 || quantile > 1) {
            throw new IllegalArgumentException("quantiles should be in [0, 1] range");
        }

        if (centroidCount == 0) {
            return Double.NaN;
        }

        mergeIfNeeded(internalCompressionFactor(compression));

        if (centroidCount == 1) {
            return means[0];
        }

        // offset into the theoretical sequence of all values
        double offset = quantile * totalWeight;

        // lowest value
        if (offset < 1) {
            return min;
        }
        // between bottom and first centroid
        if (offset < weights[0] / 2) {
            return min + interpolate(offset, 1, min, weights[0] / 2, means[0]);
        }
        // between last centroid and top, but not the greatest value
        if (offset <= totalWeight - 1 && totalWeight - offset <= weights[centroidCount - 1] / 2 && weights[centroidCount - 1] / 2 > 1) {
            return valueInUpperTail(offset);
        }
        // greatest value
        if (offset >= totalWeight - 1) {
            return max;
        }

        double weightSoFar = weights[0] / 2;
        int currentCentroid = 0;
        double delta = (weights[currentCentroid] + weights[currentCentroid + 1]) / 2;
        while (currentCentroid < centroidCount - 1 && weightSoFar + delta <= offset) {
            weightSoFar += delta;
            currentCentroid++;
            if (currentCentroid < centroidCount - 1) {
                delta = (weights[currentCentroid] + weights[currentCentroid + 1]) / 2;
            }
        }
        // past the last centroid
        if (currentCentroid == centroidCount - 1) {
            // between last centroid and top, but not the greatest value
            if (offset <= totalWeight - 1 && weights[centroidCount - 1] / 2 > 1) {
                return valueInUpperTail(offset);
            }
            // greatest value
            return max;
        }
        return valueBetweenCentroids(currentCentroid, offset - weightSoFar, delta);
    }

    // value for an offset between the last centroid and the top, but not the greatest value
    private double valueInUpperTail(double offset)
    {
        // we interpolate back from the end, so the value is negative
        return max + interpolate(totalWeight - offset, 1, max, weights[centroidCount - 1] / 2, means[centroidCount - 1]);
    }

    // value for an offset that falls between currentCentroid and the next one, given relative to the midpoint of currentCentroid
    private double valueBetweenCentroids(int currentCentroid, double offsetFromCentroid, double sectionLength)
    {
        // single-sample cluster on the left (current centroid) and the quantile falls within that cluster
        if (weights[currentCentroid] == 1 && offsetFromCentroid < weights[currentCentroid] / 2) {
            return means[currentCentroid];
        }
        // single-sample cluster on the right (next centroid) and the quantile falls within that cluster
        if (weights[currentCentroid + 1] == 1 && offsetFromCentroid >= weights[currentCentroid] / 2) {
            return means[currentCentroid + 1];
        }
        // the quantile falls within a multi-sample cluster. If the other cluster is single-sample, we can exclude it from interpolation
        double interpolationOffset = offsetFromCentroid;
        double interpolationSectionLength = sectionLength;
        if (weights[currentCentroid] == 1) {
            interpolationOffset -= weights[currentCentroid] / 2;
            interpolationSectionLength = weights[currentCentroid + 1] / 2;
        }
        else if (weights[currentCentroid + 1] == 1) {
            interpolationSectionLength = weights[currentCentroid] / 2;
        }
        return means[currentCentroid] + interpolate(interpolationOffset, 0, means[currentCentroid], interpolationSectionLength, means[currentCentroid + 1]);
    }

    public List<Double> valuesAt(List<Double> quantiles)
    {
        return Doubles.asList(valuesAt(Doubles.toArray(quantiles)));
    }

    // valueAt() mirrors the edge checks and the centroid walk of this method: keep the two in sync
    public double[] valuesAt(double... quantiles)
    {
        if (quantiles.length == 0) {
            return new double[0];
        }

        validateQuantilesArgument(quantiles);

        double[] result = new double[quantiles.length];

        if (centroidCount == 0) {
            Arrays.fill(result, Double.NaN);
            return result;
        }

        mergeIfNeeded(internalCompressionFactor(compression));

        if (centroidCount == 1) {
            Arrays.fill(result, means[0]);
            return result;
        }

        // offsets into the theoretical sequence of all values
        for (int i = 0; i < result.length; i++) {
            result[i] = quantiles[i] * totalWeight;
        }

        int index = 0;
        // lowest value
        while (index < result.length && result[index] < 1) {
            result[index] = min;
            index++;
        }
        // between bottom and first centroid
        while (index < result.length && result[index] < weights[0] / 2) {
            result[index] = (min + interpolate(result[index], 1, min, weights[0] / 2, means[0]));
            index++;
        }
        // between last centroid and top, but not the greatest value
        while (index < result.length && result[index] <= totalWeight - 1 && totalWeight - result[index] <= weights[centroidCount - 1] / 2 && weights[centroidCount - 1] / 2 > 1) {
            result[index] = valueInUpperTail(result[index]);
            index++;
        }
        // greatest value
        if (index < result.length && result[index] >= totalWeight - 1) {
            Arrays.fill(result, index, result.length, max);
            return result;
        }

        double weightSoFar = weights[0] / 2;
        int currentCentroid = 0;
        while (index < result.length) {
            double delta = (weights[currentCentroid] + weights[currentCentroid + 1]) / 2;
            while (currentCentroid < centroidCount - 1 && weightSoFar + delta <= result[index]) {
                weightSoFar += delta;
                currentCentroid++;
                if (currentCentroid < centroidCount - 1) {
                    delta = (weights[currentCentroid] + weights[currentCentroid + 1]) / 2;
                }
            }
            // past the last centroid
            if (currentCentroid == centroidCount - 1) {
                // between last centroid and top, but not the greatest value
                while (index < result.length && result[index] <= totalWeight - 1 && weights[centroidCount - 1] / 2 > 1) {
                    result[index] = valueInUpperTail(result[index]);
                    index++;
                }
                // greatest value
                if (index < result.length) {
                    Arrays.fill(result, index, result.length, max);
                }
                return result;
            }
            result[index] = valueBetweenCentroids(currentCentroid, result[index] - weightSoFar, delta);
            index++;
        }

        return result;
    }

    private static void validateQuantilesArgument(double[] quantiles)
    {
        for (int i = 0; i < quantiles.length; i++) {
            double quantile = quantiles[i];
            if (i > 0 && quantile < quantiles[i - 1]) {
                throw new IllegalArgumentException("quantiles must be sorted in increasing order");
            }
            else if (quantile < 0 || quantile > 1) {
                throw new IllegalArgumentException("quantiles should be in [0, 1] range");
            }
        }
    }

    /**
     * Serializes this digest in the legacy fixed-width format, which every version of
     * {@link #deserialize(Slice)} can read.
     */
    public Slice serialize()
    {
        merge(compression);
        return serializeInternal();
    }

    /**
     * Serializes this digest in the compact format: means as deltas of their sortable-long encodings
     * and weights as integers when all are integral, bit-packed in groups of eight at the width of the
     * group's widest value, and header fields omitted when they can be recomputed. The result is
     * usually about half the size of {@link #serialize()}; in the worst case (every delta and weight
     * needs all 64 bits) it is larger by the width byte of each group.
     *
     * <p>Every reader must be on a version whose {@link #deserialize(Slice)} understands this format.
     */
    public Slice serializeCompact()
    {
        merge(compression);
        return serializeCompactInternal();
    }

    @VisibleForTesting
    Slice serializeLegacy()
    {
        merge(compression);
        return serializeInternal();
    }

    private Slice serializeCompactInternal()
    {
        // one pass over the weights decides whether they fit integers and whether totalWeight is redundant
        boolean weightsIntegral = true;
        double weightSum = 0;
        for (int i = 0; i < centroidCount; i++) {
            double weight = weights[i];
            weightSum += weight;
            // reject fractional, negative, and values outside the exactly-representable long range
            if (weight < 0 || weight >= 0x1p63 || (double) (long) weight != weight) {
                weightsIntegral = false;
            }
        }

        int flags = 0;
        if (compression == DEFAULT_COMPRESSION) {
            flags |= DEFAULT_COMPRESSION_FLAG;
        }
        if (centroidCount > 0 && sameBits(min, means[0]) && sameBits(max, means[centroidCount - 1])) {
            flags |= MIN_MAX_FROM_MEANS_FLAG;
        }
        if (sameBits(totalWeight, weightSum)) {
            flags |= TOTAL_WEIGHT_FROM_WEIGHTS_FLAG;
        }
        if (weightsIntegral) {
            flags |= WEIGHTS_INTEGRAL_FLAG;
        }

        // Sized for the worst case (full header, every value 64 bits, a width byte per group, a long of
        // slack for the last whole-long store) and trimmed at the end: one copy measured cheaper than a
        // pass working out every group's width up front.
        byte[] bytes = new byte[COMPACT_HEADER_MAX_SIZE + SIZE_OF_DOUBLE + 2 * (SIZE_OF_LONG * centroidCount + centroidCount / GROUP + 1) + SIZE_OF_LONG];
        Slice result = Slices.wrappedBuffer(bytes);
        long[] group = new long[GROUP];
        int position = 0;
        bytes[position++] = COMPACT_FORMAT_TAG;
        bytes[position++] = (byte) flags;
        if ((flags & MIN_MAX_FROM_MEANS_FLAG) == 0) {
            result.setDouble(position, min);
            result.setDouble(position + SIZE_OF_DOUBLE, max);
            position += 2 * SIZE_OF_DOUBLE;
        }
        if ((flags & DEFAULT_COMPRESSION_FLAG) == 0) {
            result.setDouble(position, compression);
            position += SIZE_OF_DOUBLE;
        }
        if ((flags & TOTAL_WEIGHT_FROM_WEIGHTS_FLAG) == 0) {
            result.setDouble(position, totalWeight);
            position += SIZE_OF_DOUBLE;
        }
        position = writeVarInt(result, position, centroidCount);

        if (centroidCount > 0) {
            result.setDouble(position, means[0]);
            position += SIZE_OF_DOUBLE;
            position = writeMeans(bytes, position, means, centroidCount, group);
        }

        if (weightsIntegral) {
            position = writeWeights(bytes, position, weights, centroidCount, group);
        }
        else {
            for (int i = 0; i < centroidCount; i++) {
                result.setDouble(position, weights[i]);
                position += SIZE_OF_DOUBLE;
            }
        }

        return Slices.wrappedBuffer(Arrays.copyOf(bytes, position));
    }

    private static int writeMeans(byte[] output, int position, double[] means, int centroidCount, long[] group)
    {
        int count = centroidCount - 1;
        long previous = doubleToSortableLongBits(means[0]);
        for (int i = 0; i < count; i += GROUP) {
            int size = Math.min(GROUP, count - i);
            long bits = 0;
            for (int k = 0; k < size; k++) {
                long sortable = doubleToSortableLongBits(means[i + k + 1]);
                long delta = sortable - previous;
                previous = sortable;
                group[k] = delta;
                bits |= delta;
            }
            position = pack(output, position, group, size, bits);
        }
        return position;
    }

    private static int writeWeights(byte[] output, int position, double[] weights, int centroidCount, long[] group)
    {
        for (int i = 0; i < centroidCount; i += GROUP) {
            int size = Math.min(GROUP, centroidCount - i);
            long bits = 0;
            for (int k = 0; k < size; k++) {
                long weight = (long) weights[i + k];
                group[k] = weight;
                bits |= weight;
            }
            position = pack(output, position, group, size, bits);
        }
        return position;
    }

    // Writes the group's width byte and its values at that width. Whole-long stores spill zeros past
    // the packed bits into bytes that are written afterwards or trimmed.
    private static int pack(byte[] output, int position, long[] values, int size, long bits)
    {
        int width = Long.SIZE - Long.numberOfLeadingZeros(bits);
        output[position++] = (byte) width;
        long accumulator = 0;
        int filled = 0;
        for (int k = 0; k < size; k++) {
            long value = values[k];
            accumulator |= value << filled;
            filled += width;
            if (filled >= Long.SIZE) {
                LONG_LITTLE_ENDIAN.set(output, position, accumulator);
                position += SIZE_OF_LONG;
                filled -= Long.SIZE;
                // the bits of the value that did not fit, if any
                accumulator = (filled == 0) ? 0 : value >>> (width - filled);
            }
        }
        if (filled > 0) {
            LONG_LITTLE_ENDIAN.set(output, position, accumulator);
            position += (filled + Byte.SIZE - 1) >>> 3;
        }
        return position;
    }

    private static int writeVarInt(Slice output, int position, int value)
    {
        while ((value & ~0x7F) != 0) {
            output.setByte(position++, (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        output.setByte(position++, value);
        return position;
    }

    private static double sum(double[] values, int count)
    {
        double sum = 0;
        for (int i = 0; i < count; i++) {
            sum += values[i];
        }
        return sum;
    }

    private static boolean sameBits(double a, double b)
    {
        return Double.doubleToRawLongBits(a) == Double.doubleToRawLongBits(b);
    }

    private Slice serializeInternal()
    {
        Slice result = Slices.allocate(serializedSizeInBytes());
        SliceOutput output = result.getOutput();

        output.writeByte(TDigest.FORMAT_TAG);
        output.writeDouble(min);
        output.writeDouble(max);
        output.writeDouble(compression);
        output.writeDouble(totalWeight);
        output.writeInt(centroidCount);
        for (int i = 0; i < centroidCount; i++) {
            output.writeDouble(means[i]);
        }
        for (int i = 0; i < centroidCount; i++) {
            output.writeDouble(weights[i]);
        }

        checkState(!output.isWritable(), "Expected serialized size doesn't match actual written size");

        return result;
    }

    public int serializedSizeInBytes()
    {
        return SizeOf.SIZE_OF_BYTE + // format
                SizeOf.SIZE_OF_DOUBLE + // min
                SizeOf.SIZE_OF_DOUBLE + // max
                SizeOf.SIZE_OF_DOUBLE + // compression
                SizeOf.SIZE_OF_DOUBLE + // totalWeight
                SizeOf.SIZE_OF_INT + // centroid count
                SizeOf.SIZE_OF_DOUBLE * centroidCount + // means
                SizeOf.SIZE_OF_DOUBLE * centroidCount; // weights
    }

    public int estimatedInMemorySizeInBytes()
    {
        return (int) (T_DIGEST_SIZE +
                SizeOf.sizeOf(means) +
                SizeOf.sizeOf(weights) +
                SizeOf.sizeOf(tempMeans) +
                SizeOf.sizeOf(tempWeights));
    }

    private void merge(double compression)
    {
        if (centroidCount == 0) {
            return;
        }

        ensureMergeBuffersCapacity();

        // leave means[0, centroidCount) (and weights, in lockstep) fully sorted ascending
        sortCentroids();

        // Process the sorted centroids in alternating directions on successive merges to avoid
        // systematic bias. Rather than physically reversing means[]/weights[] for a backward pass,
        // walk them from the high end: the compacted output still lands in the temp buffers in
        // processing order and is reversed once below to restore ascending order.
        int step = backwards ? -1 : 1;
        int start = backwards ? centroidCount - 1 : 0;
        int end = backwards ? -1 : centroidCount;

        double centroidMean = means[start];
        double centroidWeight = weights[start];

        int lastCentroid = 0;
        tempMeans[lastCentroid] = centroidMean;
        tempWeights[lastCentroid] = centroidWeight;

        double weightSoFar = 0;
        double normalizer = normalizer(compression, totalWeight);
        double currentQuantile = 0;
        double currentQuantileMaxClusterSize = maxRelativeClusterSize(currentQuantile, normalizer);

        for (int i = start + step; i != end; i += step) {
            double entryWeight = weights[i];
            double entryMean = means[i];

            double tentativeWeight = centroidWeight + entryWeight;
            double tentativeQuantile = Math.min((weightSoFar + tentativeWeight) / totalWeight, 1);

            double maxClusterWeight = totalWeight * Math.min(currentQuantileMaxClusterSize, maxRelativeClusterSize(tentativeQuantile, normalizer));
            if (tentativeWeight <= maxClusterWeight) {
                // weighted average of the two centroids
                centroidMean = centroidMean + (entryMean - centroidMean) * entryWeight / tentativeWeight;
                centroidWeight = tentativeWeight;
            }
            else {
                lastCentroid++;

                weightSoFar += centroidWeight;
                currentQuantile = weightSoFar / totalWeight;
                currentQuantileMaxClusterSize = maxRelativeClusterSize(currentQuantile, normalizer);

                centroidWeight = entryWeight;
                centroidMean = entryMean;
            }

            tempMeans[lastCentroid] = centroidMean;
            tempWeights[lastCentroid] = centroidWeight;
        }

        centroidCount = lastCentroid + 1;

        if (backwards) {
            Doubles.reverse(tempMeans, 0, centroidCount);
            Doubles.reverse(tempWeights, 0, centroidCount);
        }
        backwards = !backwards;

        // the compacted output lives in the temp buffers; swap them in as the live arrays
        swapMergeBuffers();

        // the buffer is now fully sorted (ascending) and compressed
        sortedPrefixLength = centroidCount;

        // everything pending has been folded in; a later mergeIfNeeded()/mergeWith() can now skip
        // re-merging an already-compacted digest (avoiding the temp-buffer allocation it would do)
        needsMerge = false;
    }

    private void sortCentroids()
    {
        // means[0, sortedPrefixLength) is already ascending. If nothing was appended since the last
        // merge, the whole buffer is already sorted.
        if (sortedPrefixLength >= centroidCount) {
            return;
        }

        // sort only the unsorted tail
        DoubleArrays.sort(means, weights, sortedPrefixLength, centroidCount);

        // merge the sorted prefix run with the just-sorted tail run into a single ascending order
        if (sortedPrefixLength > 0) {
            mergeSortedRuns();
        }
    }

    private void mergeSortedRuns()
    {
        // means[0, sortedPrefixLength) and means[sortedPrefixLength, centroidCount) (with their
        // weights) are each ascending; merge them into the temp buffers, then swap them in.
        int left = 0;
        int right = sortedPrefixLength;
        int out = 0;
        while (left < sortedPrefixLength && right < centroidCount) {
            if (means[left] <= means[right]) {
                tempMeans[out] = means[left];
                tempWeights[out] = weights[left];
                left++;
            }
            else {
                tempMeans[out] = means[right];
                tempWeights[out] = weights[right];
                right++;
            }
            out++;
        }
        while (left < sortedPrefixLength) {
            tempMeans[out] = means[left];
            tempWeights[out] = weights[left];
            left++;
            out++;
        }
        while (right < centroidCount) {
            tempMeans[out] = means[right];
            tempWeights[out] = weights[right];
            right++;
            out++;
        }

        swapMergeBuffers();
    }

    private void swapMergeBuffers()
    {
        // The temp buffers and the live arrays are interchangeable scratch of equal length, so swap
        // references instead of copying the freshly written temp buffers back into means/weights.
        double[] tempMeansSwap = means;
        means = tempMeans;
        tempMeans = tempMeansSwap;

        double[] tempWeightsSwap = weights;
        weights = tempWeights;
        tempWeights = tempWeightsSwap;
    }

    @VisibleForTesting
    void forceMerge()
    {
        merge(internalCompressionFactor(compression));
    }

    @VisibleForTesting
    int getCentroidCount()
    {
        return centroidCount;
    }

    private void mergeIfNeeded(double compression)
    {
        if (needsMerge) {
            merge(compression);
            needsMerge = false;
        }
    }

    private void ensureCapacity(int newSize)
    {
        if (means.length < newSize) {
            means = Arrays.copyOf(means, newSize);
            weights = Arrays.copyOf(weights, newSize);
        }
    }

    private void ensureMergeBuffersCapacity()
    {
        // The temp buffers serve as scratch for both the run merge and the compaction output, so
        // they must hold every centroid currently in means[]/weights[].
        if (tempMeans == null || tempMeans.length < means.length) {
            tempMeans = new double[means.length];
            tempWeights = new double[means.length];
        }
    }

    private static double interpolate(double x, double x0, double y0, double x1, double y1)
    {
        return (x - x0) / (x1 - x0) * (y1 - y0);
    }

    private static double maxRelativeClusterSize(double quantile, double normalizer)
    {
        return quantile * (1 - quantile) / normalizer;
    }

    private static double normalizer(double compression, double weight)
    {
        return compression / (4 * Math.log(weight / compression) + 24);
    }

    private static double internalCompressionFactor(double compression)
    {
        return 2 * compression;
    }

    // the part of maxSize that is for the centroids of a compacted digest, the rest being for new values
    private int compactedCapacity()
    {
        return (int) (internalCompressionFactor(compression) + FUDGE_FACTOR);
    }

    // Maps a double's bits to a long that orders identically to the double under signed comparison,
    // so that ascending means produce ascending (hence delta-friendly) longs. Self-inverse.
    private static long doubleToSortableLongBits(double value)
    {
        long bits = Double.doubleToLongBits(value);
        return bits ^ ((bits >> 63) & Long.MAX_VALUE);
    }

    private static long sortableLongToDoubleBits(long bits)
    {
        return bits ^ ((bits >> 63) & Long.MAX_VALUE);
    }
}
