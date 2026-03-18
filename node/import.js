/**
 * Wikipedia XML Dump Importer - Node.js
 * Structured scanner import path using double buffering and batched inserts.
 */

const fs = require("fs");
const mysql = require("mysql2/promise");

const XML_FILE = "/data/dump.xml";
const BUFFER_SIZE =
  Math.max(1, Number.parseInt(process.env.VALIDATOR_BUFFER_MB || "8", 10)) *
  1024 *
  1024;
const BATCH_SIZE = Math.max(
  1,
  Number.parseInt(process.env.IMPORT_BATCH_SIZE || "2000", 10)
);
const PROGRESS_INTERVAL = 100000;

const PAGE_START = Buffer.from("<page>");
const PAGE_END = Buffer.from("</page>");
const REVISION_START = Buffer.from("<revision>");
const REVISION_END = Buffer.from("</revision>");
const TITLE_START = Buffer.from("<title>");
const TITLE_END = Buffer.from("</title>");
const NS_START = Buffer.from("<ns>");
const NS_END = Buffer.from("</ns>");
const ID_START = Buffer.from("<id>");
const ID_END = Buffer.from("</id>");
const TIMESTAMP_START = Buffer.from("<timestamp>");
const TIMESTAMP_END = Buffer.from("</timestamp>");
const MODEL_START = Buffer.from("<model>");
const MODEL_END = Buffer.from("</model>");
const FORMAT_START = Buffer.from("<format>");
const FORMAT_END = Buffer.from("</format>");
const SHA1_START = Buffer.from("<sha1>");
const SHA1_END = Buffer.from("</sha1>");
const TEXT_START = Buffer.from("<text");
const TEXT_END = Buffer.from("</text>");
const CONTRIBUTOR_START = Buffer.from("<contributor>");
const PARENT_ID_START = Buffer.from("<parentid>");
const BYTES_ATTR = Buffer.from('bytes="');

const DB_CONFIG = {
  host: process.env.DB_HOST || "mysql",
  user: process.env.DB_USER || "root",
  password: process.env.DB_PASS || "root",
  database: process.env.DB_NAME || "wikidb",
  charset: "utf8mb4",
};

const INSERT_SQL = `INSERT INTO wiki_pages (page_id, title, ns, revision_id, timestamp, model, format, text_content, text_bytes, sha1) VALUES ?`;

function isDigits(buffer) {
  if (!buffer || buffer.length === 0) return false;
  for (let i = 0; i < buffer.length; i += 1) {
    const code = buffer[i];
    if (code < 48 || code > 57) return false;
  }
  return true;
}

function sliceBetween(buffer, startTag, endTag) {
  const start = buffer.indexOf(startTag);
  if (start === -1) return null;
  const contentStart = start + startTag.length;
  const end = buffer.indexOf(endTag, contentStart);
  if (end === -1) return null;
  return buffer.subarray(contentStart, end);
}

function firstPageId(page, revisionPos) {
  const header = revisionPos === -1 ? page : page.subarray(0, revisionPos);
  return sliceBetween(header, ID_START, ID_END);
}

function firstRevisionId(revision) {
  let limit = revision.length;
  const contributorPos = revision.indexOf(CONTRIBUTOR_START);
  const parentIdPos = revision.indexOf(PARENT_ID_START);
  if (contributorPos !== -1 && contributorPos < limit) limit = contributorPos;
  if (parentIdPos !== -1 && parentIdPos < limit) limit = parentIdPos;
  return sliceBetween(revision.subarray(0, limit), ID_START, ID_END);
}

function parseTextField(revision) {
  const start = revision.indexOf(TEXT_START);
  if (start === -1) return null;
  const tagEnd = revision.indexOf(62, start);
  if (tagEnd === -1) return null;

  const tag = revision.subarray(start, tagEnd + 1);
  const selfClosing = tag.length >= 2 && tag[tag.length - 2] === 47;
  let textBytes = 0;

  const attrPos = tag.indexOf(BYTES_ATTR);
  if (attrPos !== -1) {
    const valueStart = attrPos + BYTES_ATTR.length;
    const valueEnd = tag.indexOf(34, valueStart);
    if (valueEnd === -1) return null;
    const value = tag.subarray(valueStart, valueEnd);
    if (!isDigits(value)) return null;
    textBytes = Number.parseInt(value.toString("utf8"), 10);
  }

  if (selfClosing) {
    return { text: "", textBytes };
  }

  const contentStart = tagEnd + 1;
  const contentEnd = revision.indexOf(TEXT_END, contentStart);
  if (contentEnd === -1) return null;

  return {
    text: revision.toString("utf8", contentStart, contentEnd),
    textBytes,
  };
}

function extractRow(page) {
  if (
    !page.subarray(0, PAGE_START.length).equals(PAGE_START) ||
    !page.subarray(page.length - PAGE_END.length).equals(PAGE_END)
  ) {
    return null;
  }

  const revisionPos = page.indexOf(REVISION_START);
  if (revisionPos === -1) return null;
  const revisionEndPos = page.indexOf(REVISION_END, revisionPos);
  if (revisionEndPos === -1) return null;

  const revision = page.subarray(revisionPos, revisionEndPos + REVISION_END.length);
  const pageHeader = page.subarray(0, revisionPos);

  const title = sliceBetween(pageHeader, TITLE_START, TITLE_END);
  if (!title || title.length === 0) return null;

  const ns = sliceBetween(pageHeader, NS_START, NS_END);
  if (!ns || !isDigits(ns)) return null;

  const pageId = firstPageId(page, revisionPos);
  if (!pageId || !isDigits(pageId)) return null;

  const revisionId = firstRevisionId(revision);
  if (!revisionId || !isDigits(revisionId)) return null;

  const timestamp = sliceBetween(revision, TIMESTAMP_START, TIMESTAMP_END);
  if (!timestamp || timestamp.length === 0) return null;

  const model = sliceBetween(revision, MODEL_START, MODEL_END);
  if (!model || model.length === 0) return null;

  const format = sliceBetween(revision, FORMAT_START, FORMAT_END);
  if (!format || format.length === 0) return null;

  const sha1 = sliceBetween(revision, SHA1_START, SHA1_END);
  if (!sha1 || sha1.length === 0) return null;

  const textField = parseTextField(revision);
  if (!textField) return null;

  return [
    Number.parseInt(pageId.toString("utf8"), 10),
    title.toString("utf8"),
    Number.parseInt(ns.toString("utf8"), 10),
    Number.parseInt(revisionId.toString("utf8"), 10),
    timestamp.toString("utf8").replace("T", " ").replace("Z", ""),
    model.toString("utf8"),
    format.toString("utf8"),
    textField.text,
    textField.textBytes,
    sha1.toString("utf8"),
  ];
}

async function importData() {
  const conn = await mysql.createConnection(DB_CONFIG);
  await conn.execute("SET autocommit=0");
  await conn.execute("SET unique_checks=0");
  await conn.execute("SET foreign_key_checks=0");

  const handle = await fs.promises.open(XML_FILE, "r");
  const start = Date.now();
  let totalInserted = 0;
  let batch = [];
  let carry = Buffer.alloc(0);
  let offset = 0;
  let current = Buffer.allocUnsafe(BUFFER_SIZE);
  let next = Buffer.allocUnsafe(BUFFER_SIZE);

  async function flushBatch() {
    if (batch.length === 0) return;
    const rows = batch;
    batch = [];
    await conn.query(INSERT_SQL, [rows]);
    await conn.execute("COMMIT");
    totalInserted += rows.length;

    if (totalInserted % PROGRESS_INTERVAL === 0) {
      const elapsed = (Date.now() - start) / 1000;
      const rate = totalInserted / elapsed;
      console.log(
        `[Progress] ${totalInserted} rows in ${elapsed.toFixed(1)}s (${rate.toFixed(0)} rows/s)`
      );
    }
  }

  function processCarry(chunk) {
    let merged = Buffer.concat([carry, chunk]);
    let consumed = 0;

    while (true) {
      const pageStart = merged.indexOf(PAGE_START, consumed);
      if (pageStart === -1) {
        if (merged.length - consumed > PAGE_START.length) {
          carry = merged.subarray(Math.max(merged.length - PAGE_START.length, consumed));
        } else {
          carry = merged.subarray(consumed);
        }
        return;
      }

      const pageEndRel = merged.indexOf(PAGE_END, pageStart);
      if (pageEndRel === -1) {
        carry = merged.subarray(pageStart);
        return;
      }

      const pageEnd = pageEndRel + PAGE_END.length;
      const row = extractRow(merged.subarray(pageStart, pageEnd));
      if (row) {
        batch.push(row);
      }
      consumed = pageEnd;
    }
  }

  try {
    let pendingRead = handle.read(current, 0, BUFFER_SIZE, offset);

    while (true) {
      const { bytesRead } = await pendingRead;
      if (bytesRead === 0) break;

      offset += bytesRead;
      pendingRead = handle.read(next, 0, BUFFER_SIZE, offset);
      processCarry(current.subarray(0, bytesRead));

      if (batch.length >= BATCH_SIZE) {
        await flushBatch();
      }

      const tmp = current;
      current = next;
      next = tmp;
    }

    await flushBatch();
  } finally {
    await handle.close();
    await conn.execute("SET unique_checks=1");
    await conn.execute("SET foreign_key_checks=1");
    await conn.execute("SET autocommit=1");
    await conn.end();
  }

  const elapsed = (Date.now() - start) / 1000;
  const rate = totalInserted / elapsed;
  console.log(`\n${"=".repeat(50)}`);
  console.log("Import Complete");
  console.log("=".repeat(50));
  console.log(`Total inserted: ${totalInserted}`);
  console.log(`Time:           ${elapsed.toFixed(2)}s`);
  console.log(`Rate:           ${rate.toFixed(0)} rows/s`);
  console.log(`\nINSERT_RESULT: ${elapsed.toFixed(2)} ${totalInserted}`);
}

importData().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
