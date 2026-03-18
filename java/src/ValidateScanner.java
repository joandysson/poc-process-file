import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Specialized byte-scanner validator.
 * Mirrors the fast Go approach by scanning <page>...</page> slices and
 * validating expected tags directly in bytes.
 */
public class ValidateScanner {

    private static final String XML_FILE = "/data/dump.xml";
    private static final int DEFAULT_INPUT_BUFFER_SIZE = 16 * 1024 * 1024;
    private static final int PROGRESS_INTERVAL = 10000;

    private static final byte[] PAGE_START = "<page>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PAGE_END = "</page>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] REVISION_START = "<revision>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] REVISION_END = "</revision>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TITLE_START = "<title>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TITLE_END = "</title>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NS_START = "<ns>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NS_END = "</ns>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ID_START = "<id>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ID_END = "</id>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TIMESTAMP_START = "<timestamp>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TIMESTAMP_END = "</timestamp>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] MODEL_START = "<model>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] MODEL_END = "</model>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FORMAT_START = "<format>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FORMAT_END = "</format>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SHA1_START = "<sha1>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SHA1_END = "</sha1>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TEXT_START = "<text".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CONTRIBUTOR_START = "<contributor>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PARENT_ID_START = "<parentid>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BYTES_ATTR = "bytes=\"".getBytes(StandardCharsets.UTF_8);
    private static final long NOT_FOUND = -1L;

    private static int getInputBufferSize() {
        String raw = System.getenv("VALIDATOR_BUFFER_MB");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_INPUT_BUFFER_SIZE;
        }
        try {
            int value = Integer.parseInt(raw);
            return Math.max(1, value) * 1024 * 1024;
        } catch (NumberFormatException ignored) {
            return DEFAULT_INPUT_BUFFER_SIZE;
        }
    }

    private static boolean isPrefetchEnabled() {
        return "1".equals(System.getenv("VALIDATOR_PREFETCH"));
    }

    private static final class Chunk {
        private final byte[] data;
        private final int length;
        private final boolean eof;
        private final IOException error;

        private Chunk(byte[] data, int length, boolean eof, IOException error) {
            this.data = data;
            this.length = length;
            this.eof = eof;
            this.error = error;
        }
    }

    private static final class PrefetchInputStream extends InputStream {
        private final ArrayBlockingQueue<Chunk> ready = new ArrayBlockingQueue<>(2);
        private final ArrayBlockingQueue<byte[]> recycle = new ArrayBlockingQueue<>(2);
        private byte[] current;
        private int currentLength;
        private int offset;

        private PrefetchInputStream(InputStream source, int bufferSize) {
            recycle.add(new byte[bufferSize]);
            recycle.add(new byte[bufferSize]);

            Thread producer = new Thread(() -> {
                try (InputStream input = source) {
                    while (true) {
                        byte[] buffer = recycle.take();
                        int read = input.read(buffer);
                        if (read == -1) {
                            ready.put(new Chunk(null, 0, true, null));
                            return;
                        }
                        ready.put(new Chunk(buffer, read, false, null));
                    }
                } catch (IOException e) {
                    try {
                        ready.put(new Chunk(null, 0, false, e));
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "scanner-prefetch");
            producer.setDaemon(true);
            producer.start();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (current == null || offset >= currentLength) {
                if (current != null) {
                    recycle.offer(current);
                    current = null;
                }
                Chunk chunk;
                try {
                    chunk = ready.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for prefetched data", e);
                }
                if (chunk.error != null) {
                    throw chunk.error;
                }
                if (chunk.eof) {
                    return -1;
                }
                current = chunk.data;
                currentLength = chunk.length;
                offset = 0;
            }

            int copied = Math.min(len, currentLength - offset);
            System.arraycopy(current, offset, b, off, copied);
            offset += copied;
            return copied;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read == -1 ? -1 : (one[0] & 0xFF);
        }
    }

    private static int indexOf(byte[] data, int from, int length, byte[] pattern) {
        int max = length - pattern.length;
        for (int i = from; i <= max; i++) {
            int j = 0;
            while (j < pattern.length && data[i + j] == pattern[j]) {
                j++;
            }
            if (j == pattern.length) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isDigits(byte[] data, int start, int end) {
        if (end <= start) {
            return false;
        }
        for (int i = start; i < end; i++) {
            byte b = data[i];
            if (b < '0' || b > '9') {
                return false;
            }
        }
        return true;
    }

    private static long packRange(int start, int end) {
        return ((long) start << 32) | (end & 0xffffffffL);
    }

    private static int rangeStart(long range) {
        return (int) (range >>> 32);
    }

    private static int rangeEnd(long range) {
        return (int) range;
    }

    private static long sliceBetween(byte[] data, int start, int length, byte[] open, byte[] close) {
        int openPos = indexOf(data, start, start + length, open);
        if (openPos == -1) {
            return NOT_FOUND;
        }
        int contentStart = openPos + open.length;
        int closePos = indexOf(data, contentStart, start + length, close);
        if (closePos == -1) {
            return NOT_FOUND;
        }
        return packRange(contentStart, closePos);
    }

    private static long firstPageId(byte[] page, int pageStart, int pageLength, int revisionPos) {
        int searchLength = revisionPos >= 0 ? revisionPos - pageStart : pageLength;
        return sliceBetween(page, pageStart, searchLength, ID_START, ID_END);
    }

    private static long firstRevisionId(byte[] data, int revisionStart, int revisionLength) {
        int revisionEnd = revisionStart + revisionLength;
        int contributorPos = indexOf(data, revisionStart, revisionEnd, CONTRIBUTOR_START);
        int parentIdPos = indexOf(data, revisionStart, revisionEnd, PARENT_ID_START);
        int searchEnd = revisionEnd;
        if (contributorPos != -1 && contributorPos < searchEnd) {
            searchEnd = contributorPos;
        }
        if (parentIdPos != -1 && parentIdPos < searchEnd) {
            searchEnd = parentIdPos;
        }
        return sliceBetween(data, revisionStart, searchEnd - revisionStart, ID_START, ID_END);
    }

    private static int hasTextTag(byte[] data, int revisionStart, int revisionLength) {
        int revisionEnd = revisionStart + revisionLength;
        int start = indexOf(data, revisionStart, revisionEnd, TEXT_START);
        if (start == -1) {
            return 0;
        }
        int tagEnd = start;
        while (tagEnd < revisionEnd && data[tagEnd] != '>') {
            tagEnd++;
        }
        if (tagEnd >= revisionEnd) {
            return 0;
        }
        int attrPos = indexOf(data, start, tagEnd + 1, BYTES_ATTR);
        if (attrPos == -1) {
            return 1;
        }
        int attrStart = attrPos + BYTES_ATTR.length;
        int attrEnd = attrStart;
        while (attrEnd < tagEnd && data[attrEnd] != '"') {
            attrEnd++;
        }
        if (attrEnd >= tagEnd) {
            return -1;
        }
        return isDigits(data, attrStart, attrEnd) ? 1 : -1;
    }

    private static boolean validatePage(byte[] page, int pageStart, int pageLength) {
        int pageEnd = pageStart + pageLength;
        int revisionPos = indexOf(page, pageStart, pageEnd, REVISION_START);
        if (revisionPos == -1) {
            return false;
        }
        int revisionEndStart = indexOf(page, revisionPos, pageEnd, REVISION_END);
        if (revisionEndStart == -1) {
            return false;
        }
        int revisionLength = revisionEndStart + REVISION_END.length - revisionPos;

        long title = sliceBetween(page, pageStart, revisionPos - pageStart, TITLE_START, TITLE_END);
        if (title == NOT_FOUND || rangeEnd(title) <= rangeStart(title)) {
            return false;
        }

        long ns = sliceBetween(page, pageStart, revisionPos - pageStart, NS_START, NS_END);
        if (ns == NOT_FOUND || !isDigits(page, rangeStart(ns), rangeEnd(ns))) {
            return false;
        }

        long pageId = firstPageId(page, pageStart, pageLength, revisionPos);
        if (pageId == NOT_FOUND || !isDigits(page, rangeStart(pageId), rangeEnd(pageId))) {
            return false;
        }

        long revisionId = firstRevisionId(page, revisionPos, revisionLength);
        if (revisionId == NOT_FOUND || !isDigits(page, rangeStart(revisionId), rangeEnd(revisionId))) {
            return false;
        }

        long timestamp = sliceBetween(page, revisionPos, revisionLength, TIMESTAMP_START, TIMESTAMP_END);
        if (timestamp == NOT_FOUND || rangeEnd(timestamp) <= rangeStart(timestamp)) {
            return false;
        }

        long model = sliceBetween(page, revisionPos, revisionLength, MODEL_START, MODEL_END);
        if (model == NOT_FOUND || rangeEnd(model) <= rangeStart(model)) {
            return false;
        }

        long format = sliceBetween(page, revisionPos, revisionLength, FORMAT_START, FORMAT_END);
        if (format == NOT_FOUND || rangeEnd(format) <= rangeStart(format)) {
            return false;
        }

        long sha1 = sliceBetween(page, revisionPos, revisionLength, SHA1_START, SHA1_END);
        if (sha1 == NOT_FOUND || rangeEnd(sha1) <= rangeStart(sha1)) {
            return false;
        }

        return hasTextTag(page, revisionPos, revisionLength) > 0;
    }

    public static void main(String[] args) throws Exception {
        int inputBufferSize = getInputBufferSize();
        InputStream baseInput = new BufferedInputStream(new FileInputStream(XML_FILE), inputBufferSize);
        InputStream input = isPrefetchEnabled()
            ? new PrefetchInputStream(baseInput, inputBufferSize)
            : baseInput;

        long totalPages = 0;
        long validPages = 0;
        long errorCount = 0;
        long start = System.currentTimeMillis();

        byte[] readBuffer = new byte[inputBufferSize];
        byte[] carry = new byte[inputBufferSize * 2];
        int carryLength = 0;

        try (InputStream stream = input) {
            while (true) {
                int read = stream.read(readBuffer);
                if (read == -1) {
                    break;
                }

                if (carryLength + read > carry.length) {
                    byte[] grown = new byte[Math.max(carry.length * 2, carryLength + read)];
                    System.arraycopy(carry, 0, grown, 0, carryLength);
                    carry = grown;
                }
                System.arraycopy(readBuffer, 0, carry, carryLength, read);
                carryLength += read;

                int consumed = 0;
                while (true) {
                    int pageStart = indexOf(carry, consumed, carryLength, PAGE_START);
                    if (pageStart == -1) {
                        int tailStart = Math.max(consumed, carryLength - PAGE_START.length);
                        int remaining = carryLength - tailStart;
                        System.arraycopy(carry, tailStart, carry, 0, remaining);
                        carryLength = remaining;
                        break;
                    }

                    int pageEndStart = indexOf(carry, pageStart, carryLength, PAGE_END);
                    if (pageEndStart == -1) {
                        int remaining = carryLength - pageStart;
                        System.arraycopy(carry, pageStart, carry, 0, remaining);
                        carryLength = remaining;
                        break;
                    }

                    int pageEnd = pageEndStart + PAGE_END.length;
                    int pageLength = pageEnd - pageStart;
                    totalPages++;
                    if (validatePage(carry, pageStart, pageLength)) {
                        validPages++;
                    } else {
                        errorCount++;
                    }

                    if (totalPages % PROGRESS_INTERVAL == 0) {
                        double elapsed = (System.currentTimeMillis() - start) / 1000.0;
                        System.out.printf("[Progress] %d pages processed in %.1fs (valid=%d, errors=%d)%n",
                            totalPages, elapsed, validPages, errorCount);
                        System.out.flush();
                    }

                    int remaining = carryLength - pageEnd;
                    if (remaining > 0) {
                        System.arraycopy(carry, pageEnd, carry, 0, remaining);
                    }
                    carryLength = remaining;
                    consumed = 0;
                }
            }
        }

        double elapsed = (System.currentTimeMillis() - start) / 1000.0;

        System.out.println("\n==================================================");
        System.out.println("Validation Complete");
        System.out.println("==================================================");
        System.out.printf("Total pages:  %d%n", totalPages);
        System.out.printf("Valid pages:  %d%n", validPages);
        System.out.printf("Errors:       %d%n", errorCount);
        System.out.printf("Time:         %.2fs%n", elapsed);
        System.out.printf("%nVALIDATION_RESULT: %.2f %d %d %d%n", elapsed, totalPages, validPages, errorCount);
        System.out.flush();
    }
}
