import javax.xml.stream.*;
import java.io.*;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Wikipedia XML Dump Validator - Java
 * Streaming validation using StAX parser.
 */
public class Validate {

    private static final String XML_FILE = "/data/dump.xml";
    private static final int DEFAULT_INPUT_BUFFER_SIZE = 4 * 1024 * 1024;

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

    public static void main(String[] args) throws Exception {
        XMLInputFactory factory = new com.ctc.wstx.stax.WstxInputFactory();
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);

        int inputBufferSize = getInputBufferSize();
        InputStream baseInput = new BufferedInputStream(new FileInputStream(XML_FILE), inputBufferSize);
        InputStream fis = isPrefetchEnabled()
            ? new PrefetchInputStream(baseInput, inputBufferSize)
            : baseInput;
        XMLStreamReader reader = factory.createXMLStreamReader(fis, "UTF-8");

        long totalPages = 0;
        long validPages = 0;
        long errorCount = 0;

        boolean pageTitleSeen = false, pageNsSeen = false, pageIdSeen = false;
        boolean pageIdValid = false, pageNsValid = false;
        boolean revIdSeen = false, revTimestampSeen = false, revModelSeen = false, revFormatSeen = false, revSha1Seen = false, revTextSeen = false;
        boolean revIdValid = false, textBytesSeen = false, textBytesValid = false;
        boolean inRevision = false, inContributor = false;
        String currentTag = "";

        long start = System.currentTimeMillis();

        java.util.function.IntPredicate isDigit = ch -> ch >= '0' && ch <= '9';

        while (reader.hasNext()) {
            int event = reader.next();

            switch (event) {
                case XMLStreamConstants.START_ELEMENT:
                    String tag = reader.getLocalName();
                    currentTag = tag;

                    switch (tag) {
                        case "page":
                            pageTitleSeen = false; pageNsSeen = false; pageIdSeen = false;
                            pageIdValid = false; pageNsValid = false;
                            revIdSeen = false; revTimestampSeen = false; revModelSeen = false; revFormatSeen = false; revSha1Seen = false; revTextSeen = false;
                            revIdValid = false; textBytesSeen = false; textBytesValid = false;
                            inRevision = false; inContributor = false;
                            break;
                        case "revision": inRevision = true; break;
                        case "contributor": inContributor = true; break;
                        case "text":
                            String textBytes = reader.getAttributeValue(null, "bytes");
                            textBytesSeen = textBytes != null;
                            textBytesValid = textBytesSeen;
                            if (textBytesSeen) {
                                for (int i = 0; i < textBytes.length(); i++) {
                                    if (!isDigit.test(textBytes.charAt(i))) {
                                        textBytesValid = false;
                                        break;
                                    }
                                }
                            }
                            break;
                    }
                    break;

                case XMLStreamConstants.CHARACTERS:
                case XMLStreamConstants.CDATA:
                    if (inContributor) break;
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
                    if (textLength == 0) break;

                    if (inRevision) {
                        switch (currentTag) {
                            case "id":
                                if (!revIdSeen) {
                                    revIdSeen = true;
                                    revIdValid = true;
                                    for (int i = 0; i < textLength; i++) {
                                        if (!isDigit.test(textChars[textStart + i])) {
                                            revIdValid = false;
                                            break;
                                        }
                                    }
                                }
                                break;
                            case "timestamp": revTimestampSeen = true; break;
                            case "model": revModelSeen = true; break;
                            case "format": revFormatSeen = true; break;
                            case "sha1": revSha1Seen = true; break;
                            case "text": revTextSeen = true; break;
                        }
                    } else {
                        switch (currentTag) {
                            case "title": pageTitleSeen = true; break;
                            case "ns":
                                pageNsSeen = true;
                                pageNsValid = true;
                                for (int i = 0; i < textLength; i++) {
                                    if (!isDigit.test(textChars[textStart + i])) {
                                        pageNsValid = false;
                                        break;
                                    }
                                }
                                break;
                            case "id":
                                pageIdSeen = true;
                                pageIdValid = true;
                                for (int i = 0; i < textLength; i++) {
                                    if (!isDigit.test(textChars[textStart + i])) {
                                        pageIdValid = false;
                                        break;
                                    }
                                }
                                break;
                        }
                    }
                    break;

                case XMLStreamConstants.END_ELEMENT:
                    String endTag = reader.getLocalName();
                    switch (endTag) {
                        case "contributor": inContributor = false; break;
                        case "revision": inRevision = false; break;
                        case "page":
                            totalPages++;
                            boolean hasErrors = !pageTitleSeen || !pageNsSeen || !pageIdSeen ||
                                !revIdSeen || !revTimestampSeen ||
                                !revModelSeen || !revFormatSeen || !revSha1Seen || !revTextSeen ||
                                !pageIdValid || !pageNsValid || !revIdValid ||
                                (textBytesSeen && !textBytesValid);

                            if (hasErrors) {
                                errorCount++;
                            } else {
                                validPages++;
                            }

                            if (totalPages % 100000 == 0) {
                                double elapsed = (System.currentTimeMillis() - start) / 1000.0;
                                System.out.printf("[Progress] %d pages processed in %.1fs (valid=%d, errors=%d)%n",
                                    totalPages, elapsed, validPages, errorCount);
                                System.out.flush();
                            }
                            break;
                    }
                    currentTag = "";
                    break;
            }
        }

        reader.close();
        fis.close();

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
