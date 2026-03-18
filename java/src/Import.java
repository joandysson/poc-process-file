import javax.xml.stream.*;
import java.io.*;
import java.sql.*;

/**
 * Wikipedia XML Dump Importer - Java
 * Woodstox/StAX parser + JDBC batch insert with buffered input.
 */
public class Import {

    private static final String XML_FILE = "/data/dump.xml";
    private static final int DEFAULT_BATCH_SIZE = 2000;
    private static final int DEFAULT_INPUT_BUFFER_SIZE = 4 * 1024 * 1024;
    private static final long PROGRESS_INTERVAL = 100000;

    private static String getEnv(String key, String def) {
        String v = System.getenv(key);
        return (v != null && !v.isEmpty()) ? v : def;
    }

    private static int getBatchSize() {
        String raw = System.getenv("IMPORT_BATCH_SIZE");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_BATCH_SIZE;
        }
        try {
            return Math.max(1, Integer.parseInt(raw));
        } catch (NumberFormatException ignored) {
            return DEFAULT_BATCH_SIZE;
        }
    }

    private static int getInputBufferSize() {
        String raw = System.getenv("VALIDATOR_BUFFER_MB");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_INPUT_BUFFER_SIZE;
        }
        try {
            return Math.max(1, Integer.parseInt(raw)) * 1024 * 1024;
        } catch (NumberFormatException ignored) {
            return DEFAULT_INPUT_BUFFER_SIZE;
        }
    }

    public static void main(String[] args) throws Exception {
        String host = getEnv("DB_HOST", "mysql");
        String user = getEnv("DB_USER", "root");
        String pass = getEnv("DB_PASS", "root");
        String dbName = getEnv("DB_NAME", "wikidb");
        int batchSize = getBatchSize();
        int inputBufferSize = getInputBufferSize();

        String url = String.format(
            "jdbc:mysql://%s:3306/%s?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&cachePrepStmts=true&prepStmtCacheSize=256&prepStmtCacheSqlLimit=2048&useServerPrepStmts=false",
            host, dbName);

        Connection conn = DriverManager.getConnection(url, user, pass);
        conn.setAutoCommit(false);

        Statement stmt = conn.createStatement();
        stmt.execute("SET unique_checks=0");
        stmt.execute("SET foreign_key_checks=0");
        stmt.close();

        String insertSQL = "INSERT INTO wiki_pages (page_id, title, ns, revision_id, timestamp, model, format, text_content, text_bytes, sha1) VALUES (?,?,?,?,?,?,?,?,?,?)";
        PreparedStatement pstmt = conn.prepareStatement(insertSQL);

        XMLInputFactory factory = new com.ctc.wstx.stax.WstxInputFactory();
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);

        InputStream fis = new BufferedInputStream(new FileInputStream(XML_FILE), inputBufferSize);
        XMLStreamReader reader = factory.createXMLStreamReader(fis, "UTF-8");

        long totalInserted = 0;
        int batchCount = 0;

        StringBuilder pageTitle = new StringBuilder(128);
        StringBuilder pageNs = new StringBuilder(16);
        StringBuilder pageId = new StringBuilder(24);
        StringBuilder revId = new StringBuilder(24);
        StringBuilder revTimestamp = new StringBuilder(32);
        StringBuilder revModel = new StringBuilder(32);
        StringBuilder revFormat = new StringBuilder(32);
        StringBuilder revSha1 = new StringBuilder(64);
        StringBuilder revText = new StringBuilder(4096);
        String textBytes = "0";
        boolean inRevision = false;
        boolean inContributor = false;
        String currentTag = "";

        long start = System.currentTimeMillis();

        while (reader.hasNext()) {
            int event = reader.next();

            switch (event) {
                case XMLStreamConstants.START_ELEMENT:
                    String tag = reader.getLocalName();
                    currentTag = tag;

                    switch (tag) {
                        case "page":
                            pageTitle.setLength(0);
                            pageNs.setLength(0);
                            pageId.setLength(0);
                            revId.setLength(0);
                            revTimestamp.setLength(0);
                            revModel.setLength(0);
                            revFormat.setLength(0);
                            revSha1.setLength(0);
                            revText.setLength(0);
                            textBytes = "0";
                            inRevision = false;
                            inContributor = false;
                            break;
                        case "revision":
                            inRevision = true;
                            break;
                        case "contributor":
                            inContributor = true;
                            break;
                        case "text":
                            String b = reader.getAttributeValue(null, "bytes");
                            if (b != null) {
                                textBytes = b;
                            }
                            break;
                    }
                    break;

                case XMLStreamConstants.CHARACTERS:
                case XMLStreamConstants.CDATA:
                    if (inContributor) {
                        break;
                    }

                    char[] textChars = reader.getTextCharacters();
                    int textStart = reader.getTextStart();
                    int textLength = reader.getTextLength();
                    if (textLength == 0) {
                        break;
                    }

                    if (inRevision) {
                        switch (currentTag) {
                            case "id":
                                if (revId.length() == 0) {
                                    revId.append(textChars, textStart, textLength);
                                }
                                break;
                            case "timestamp":
                                revTimestamp.append(textChars, textStart, textLength);
                                break;
                            case "model":
                                revModel.append(textChars, textStart, textLength);
                                break;
                            case "format":
                                revFormat.append(textChars, textStart, textLength);
                                break;
                            case "sha1":
                                revSha1.append(textChars, textStart, textLength);
                                break;
                            case "text":
                                revText.append(textChars, textStart, textLength);
                                break;
                        }
                    } else {
                        switch (currentTag) {
                            case "title":
                                pageTitle.append(textChars, textStart, textLength);
                                break;
                            case "ns":
                                pageNs.append(textChars, textStart, textLength);
                                break;
                            case "id":
                                if (pageId.length() == 0) {
                                    pageId.append(textChars, textStart, textLength);
                                }
                                break;
                        }
                    }
                    break;

                case XMLStreamConstants.END_ELEMENT:
                    String endTag = reader.getLocalName();
                    switch (endTag) {
                        case "contributor":
                            inContributor = false;
                            break;
                        case "revision":
                            inRevision = false;
                            break;
                        case "page":
                            try {
                                long pid = Long.parseLong(pageId.toString());
                                int ns = Integer.parseInt(pageNs.toString());
                                long rid = Long.parseLong(revId.toString());
                                String ts = revTimestamp.toString().replace("T", " ").replace("Z", "");
                                long tb = Long.parseLong(textBytes);

                                pstmt.setLong(1, pid);
                                pstmt.setString(2, pageTitle.toString());
                                pstmt.setInt(3, ns);
                                pstmt.setLong(4, rid);
                                pstmt.setString(5, ts);
                                pstmt.setString(6, revModel.toString());
                                pstmt.setString(7, revFormat.toString());
                                pstmt.setString(8, revText.toString());
                                pstmt.setLong(9, tb);
                                pstmt.setString(10, revSha1.toString());
                                pstmt.addBatch();
                                batchCount++;

                                if (batchCount >= batchSize) {
                                    pstmt.executeBatch();
                                    conn.commit();
                                    totalInserted += batchCount;
                                    batchCount = 0;

                                    if (totalInserted % PROGRESS_INTERVAL == 0) {
                                        double elapsed = (System.currentTimeMillis() - start) / 1000.0;
                                        double rate = totalInserted / elapsed;
                                        System.out.printf("[Progress] %d rows in %.1fs (%.0f rows/s)%n",
                                            totalInserted, elapsed, rate);
                                        System.out.flush();
                                    }
                                }
                            } catch (Exception e) {
                                System.err.printf("[Error] Page '%s': %s%n", pageTitle, e.getMessage());
                            }
                            break;
                    }
                    currentTag = "";
                    break;
            }
        }

        if (batchCount > 0) {
            pstmt.executeBatch();
            conn.commit();
            totalInserted += batchCount;
        }

        reader.close();
        fis.close();

        stmt = conn.createStatement();
        stmt.execute("SET unique_checks=1");
        stmt.execute("SET foreign_key_checks=1");
        stmt.close();
        conn.setAutoCommit(true);

        pstmt.close();
        conn.close();

        double elapsed = (System.currentTimeMillis() - start) / 1000.0;
        double rate = totalInserted / elapsed;

        System.out.println("\n==================================================");
        System.out.println("Import Complete");
        System.out.println("==================================================");
        System.out.printf("Total inserted: %d%n", totalInserted);
        System.out.printf("Time:           %.2fs%n", elapsed);
        System.out.printf("Rate:           %.0f rows/s%n", rate);
        System.out.printf("%nINSERT_RESULT: %.2f %d%n", elapsed, totalInserted);
        System.out.flush();
    }
}
