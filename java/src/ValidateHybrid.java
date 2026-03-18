import javax.xml.stream.*;
import java.io.*;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Hybrid Wikipedia XML validator.
 * Scans the dump for <page>...</page> slices and validates each page with StAX.
 */
public class ValidateHybrid {

    private static final String XML_FILE = "/data/dump.xml";
    private static final int DEFAULT_INPUT_BUFFER_SIZE = 4 * 1024 * 1024;
    private static final int PAGE_START_MARKER_SIZE = 6;
    private static final byte[] PAGE_START = "<page>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] PAGE_END = "</page>".getBytes(java.nio.charset.StandardCharsets.UTF_8);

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
            }, "xml-prefetch");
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

    private static final class ValidationState {
        private boolean pageTitleSeen;
        private boolean pageNsSeen;
        private boolean pageIdSeen;
        private boolean pageIdValid;
        private boolean pageNsValid;
        private boolean revIdSeen;
        private boolean revTimestampSeen;
        private boolean revModelSeen;
        private boolean revFormatSeen;
        private boolean revSha1Seen;
        private boolean revTextSeen;
        private boolean revIdValid;
        private boolean textBytesSeen;
        private boolean textBytesValid;
        private boolean inRevision;
        private boolean inContributor;
        private String currentTag = "";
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

    private static boolean allDigits(char[] chars, int start, int length) {
        if (length == 0) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char ch = chars[start + i];
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean validatePage(XMLInputFactory factory, byte[] pageBytes, int length) {
        ValidationState state = new ValidationState();

        try (ByteArrayInputStream pageInput = new ByteArrayInputStream(pageBytes, 0, length)) {
            XMLStreamReader reader = factory.createXMLStreamReader(pageInput, "UTF-8");
            try {
                while (reader.hasNext()) {
                    int event = reader.next();

                    switch (event) {
                        case XMLStreamConstants.START_ELEMENT:
                            String tag = reader.getLocalName();
                            state.currentTag = tag;

                            switch (tag) {
                                case "page":
                                    break;
                                case "revision":
                                    state.inRevision = true;
                                    break;
                                case "contributor":
                                    state.inContributor = true;
                                    break;
                                case "text":
                                    String textBytes = reader.getAttributeValue(null, "bytes");
                                    state.textBytesSeen = textBytes != null;
                                    state.textBytesValid = textBytes != null;
                                    if (textBytes != null) {
                                        for (int i = 0; i < textBytes.length(); i++) {
                                            char ch = textBytes.charAt(i);
                                            if (ch < '0' || ch > '9') {
                                                state.textBytesValid = false;
                                                break;
                                            }
                                        }
                                    }
                                    break;
                            }
                            break;

                        case XMLStreamConstants.CHARACTERS:
                        case XMLStreamConstants.CDATA:
                            if (state.inContributor) {
                                break;
                            }

                            char[] textChars = reader.getTextCharacters();
                            int textStart = reader.getTextStart();
                            int textLength = reader.getTextLength();

                            while (textLength > 0 && Character.isWhitespace(textChars[textStart])) {
                                textStart++;
                                textLength--;
                            }
                            while (textLength > 0 && Character.isWhitespace(textChars[textStart + textLength - 1])) {
                                textLength--;
                            }
                            if (textLength == 0) {
                                break;
                            }

                            if (state.inRevision) {
                                switch (state.currentTag) {
                                    case "id":
                                        if (!state.revIdSeen) {
                                            state.revIdSeen = true;
                                            state.revIdValid = allDigits(textChars, textStart, textLength);
                                        }
                                        break;
                                    case "timestamp":
                                        state.revTimestampSeen = true;
                                        break;
                                    case "model":
                                        state.revModelSeen = true;
                                        break;
                                    case "format":
                                        state.revFormatSeen = true;
                                        break;
                                    case "sha1":
                                        state.revSha1Seen = true;
                                        break;
                                    case "text":
                                        state.revTextSeen = true;
                                        break;
                                }
                            } else {
                                switch (state.currentTag) {
                                    case "title":
                                        state.pageTitleSeen = true;
                                        break;
                                    case "ns":
                                        state.pageNsSeen = true;
                                        state.pageNsValid = allDigits(textChars, textStart, textLength);
                                        break;
                                    case "id":
                                        state.pageIdSeen = true;
                                        state.pageIdValid = allDigits(textChars, textStart, textLength);
                                        break;
                                }
                            }
                            break;

                        case XMLStreamConstants.END_ELEMENT:
                            String endTag = reader.getLocalName();
                            if ("contributor".equals(endTag)) {
                                state.inContributor = false;
                            } else if ("revision".equals(endTag)) {
                                state.inRevision = false;
                            }
                            state.currentTag = "";
                            break;
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException | IOException e) {
            return false;
        }

        return state.pageTitleSeen &&
            state.pageNsSeen &&
            state.pageIdSeen &&
            state.revIdSeen &&
            state.revTimestampSeen &&
            state.revModelSeen &&
            state.revFormatSeen &&
            state.revSha1Seen &&
            state.revTextSeen &&
            state.pageIdValid &&
            state.pageNsValid &&
            state.revIdValid &&
            (!state.textBytesSeen || state.textBytesValid);
    }

    public static void main(String[] args) throws Exception {
        XMLInputFactory factory = new com.ctc.wstx.stax.WstxInputFactory();
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);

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
        byte[] carry = new byte[Math.max(inputBufferSize * 2, inputBufferSize + 1024)];
        int carryLength = 0;

        try (InputStream stream = input) {
            while (true) {
                int read = stream.read(readBuffer);
                if (read == -1) {
                    break;
                }

                if (carryLength + read > carry.length) {
                    int newLength = carry.length;
                    while (newLength < carryLength + read) {
                        newLength *= 2;
                    }
                    byte[] grown = new byte[newLength];
                    System.arraycopy(carry, 0, grown, 0, carryLength);
                    carry = grown;
                }

                System.arraycopy(readBuffer, 0, carry, carryLength, read);
                carryLength += read;

                int consumed = 0;
                while (true) {
                    int pageStart = indexOf(carry, consumed, carryLength, PAGE_START);
                    if (pageStart == -1) {
                        break;
                    }

                    int pageEndStart = indexOf(carry, pageStart + PAGE_START_MARKER_SIZE, carryLength, PAGE_END);
                    if (pageEndStart == -1) {
                        if (pageStart > 0) {
                            int remaining = carryLength - pageStart;
                            System.arraycopy(carry, pageStart, carry, 0, remaining);
                            carryLength = remaining;
                        }
                        consumed = 0;
                        break;
                    }

                    int pageEnd = pageEndStart + PAGE_END.length;
                    int pageLength = pageEnd - pageStart;

                    if (pageStart != 0) {
                        System.arraycopy(carry, pageStart, carry, 0, pageLength);
                    }

                    totalPages++;
                    if (validatePage(factory, carry, pageLength)) {
                        validPages++;
                    } else {
                        errorCount++;
                    }

                    if (totalPages % 100000 == 0) {
                        double elapsed = (System.currentTimeMillis() - start) / 1000.0;
                        System.out.printf("[Progress] %d pages processed in %.1fs (valid=%d, errors=%d)%n",
                            totalPages, elapsed, validPages, errorCount);
                        System.out.flush();
                    }

                    consumed = pageLength;

                    if (consumed < carryLength) {
                        int remaining = carryLength - consumed;
                        System.arraycopy(carry, consumed, carry, 0, remaining);
                        carryLength = remaining;
                    } else {
                        carryLength = 0;
                    }
                    consumed = 0;
                }
            }
        }

        if (indexOf(carry, 0, carryLength, PAGE_START) != -1) {
            errorCount++;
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
