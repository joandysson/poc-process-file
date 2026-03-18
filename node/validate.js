/**
 * Wikipedia XML Dump Validator - Node.js
 * Specialized scanning validator over <page>...</page> blocks.
 */

const fs = require("fs");

const XML_FILE = "/data/dump.xml";
const BUFFER_SIZE =
  Math.max(1, Number.parseInt(process.env.VALIDATOR_BUFFER_MB || "8", 10)) *
  1024 *
  1024;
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

function hasValidTextTag(revision) {
  const start = revision.indexOf(TEXT_START);
  if (start === -1) return false;
  const tagEnd = revision.indexOf(62, start);
  if (tagEnd === -1) return false;
  const tag = revision.subarray(start, tagEnd + 1);
  const selfClosing = tag.length >= 2 && tag[tag.length - 2] === 47;
  if (!selfClosing && revision.indexOf(TEXT_END, tagEnd + 1) === -1) {
    return false;
  }
  const attrPos = tag.indexOf(BYTES_ATTR);
  if (attrPos === -1) return true;
  const valueStart = attrPos + BYTES_ATTR.length;
  const valueEnd = tag.indexOf(34, valueStart);
  if (valueEnd === -1) return false;
  return isDigits(tag.subarray(valueStart, valueEnd));
}

function countTag(buffer, tag) {
  let count = 0;
  let offset = 0;
  while (true) {
    const pos = buffer.indexOf(tag, offset);
    if (pos === -1) return count;
    count += 1;
    offset = pos + tag.length;
  }
}

function validatePage(page) {
  if (!page.subarray(0, PAGE_START.length).equals(PAGE_START)) return false;
  if (
    !page
      .subarray(page.length - PAGE_END.length, page.length)
      .equals(PAGE_END)
  ) {
    return false;
  }
  if (countTag(page, PAGE_START) !== 1 || countTag(page, PAGE_END) !== 1) {
    return false;
  }
  const revisionPos = page.indexOf(REVISION_START);
  if (revisionPos === -1) return false;

  const revisionEndPos = page.indexOf(REVISION_END, revisionPos);
  if (revisionEndPos === -1) return false;
  if (
    countTag(page, REVISION_START) !== 1 ||
    countTag(page, REVISION_END) !== 1
  ) {
    return false;
  }

  const revision = page.subarray(
    revisionPos,
    revisionEndPos + REVISION_END.length
  );
  const pageHeader = page.subarray(0, revisionPos);

  const title = sliceBetween(pageHeader, TITLE_START, TITLE_END);
  if (!title || title.length === 0) return false;

  const ns = sliceBetween(pageHeader, NS_START, NS_END);
  if (!ns || !isDigits(ns)) return false;

  const pageId = firstPageId(page, revisionPos);
  if (!pageId || !isDigits(pageId)) return false;

  const revisionId = firstRevisionId(revision);
  if (!revisionId || !isDigits(revisionId)) return false;

  const timestamp = sliceBetween(revision, TIMESTAMP_START, TIMESTAMP_END);
  if (!timestamp || timestamp.length === 0) return false;

  const model = sliceBetween(revision, MODEL_START, MODEL_END);
  if (!model || model.length === 0) return false;

  const format = sliceBetween(revision, FORMAT_START, FORMAT_END);
  if (!format || format.length === 0) return false;

  const sha1 = sliceBetween(revision, SHA1_START, SHA1_END);
  if (!sha1 || sha1.length === 0) return false;

  return hasValidTextTag(revision);
}

function processCarry(carry, chunk, counters, startTime) {
  let merged = Buffer.concat([carry, chunk]);
  let consumed = 0;

  while (true) {
    const orphanEndRel = merged.indexOf(PAGE_END, consumed);
    const pageStartRel = merged.indexOf(PAGE_START, consumed);
    if (
      orphanEndRel !== -1 &&
      (pageStartRel === -1 || orphanEndRel < pageStartRel)
    ) {
      counters.errorCount += 1;
      consumed = orphanEndRel + PAGE_END.length;
      continue;
    }
    if (pageStartRel === -1) {
      if (merged.length - consumed > PAGE_START.length) {
        const tailStart = Math.max(merged.length - PAGE_START.length, consumed);
        return merged.subarray(tailStart);
      }
      return merged.subarray(consumed);
    }

    const pageEndRel = merged.indexOf(PAGE_END, pageStartRel);
    if (pageEndRel === -1) {
      return merged.subarray(pageStartRel);
    }

    const pageEnd = pageEndRel + PAGE_END.length;
    const page = merged.subarray(pageStartRel, pageEnd);

    counters.totalPages += 1;
    if (validatePage(page)) {
      counters.validPages += 1;
    } else {
      counters.errorCount += 1;
    }

    if (counters.totalPages % PROGRESS_INTERVAL === 0) {
      const elapsed = ((Date.now() - startTime) / 1000).toFixed(1);
      console.log(
        `[Progress] ${counters.totalPages} pages processed in ${elapsed}s ` +
          `(valid=${counters.validPages}, errors=${counters.errorCount})`
      );
    }

    consumed = pageEnd;
  }
}

async function validate() {
  const handle = await fs.promises.open(XML_FILE, "r");
  const counters = {
    totalPages: 0,
    validPages: 0,
    errorCount: 0,
  };
  const startTime = Date.now();

  let carry = Buffer.alloc(0);
  let offset = 0;
  let current = Buffer.allocUnsafe(BUFFER_SIZE);
  let next = Buffer.allocUnsafe(BUFFER_SIZE);

  try {
    let pendingRead = handle.read(current, 0, BUFFER_SIZE, offset);

    while (true) {
      const { bytesRead } = await pendingRead;
      if (bytesRead === 0) break;

      offset += bytesRead;
      pendingRead = handle.read(next, 0, BUFFER_SIZE, offset);
      carry = processCarry(
        carry,
        current.subarray(0, bytesRead),
        counters,
        startTime
      );

      const tmp = current;
      current = next;
      next = tmp;
    }
  } finally {
    await handle.close();
  }

  const elapsed = ((Date.now() - startTime) / 1000).toFixed(2);
  if (carry.indexOf(PAGE_START) !== -1) {
    counters.errorCount += 1;
  }
  console.log(`\n${"=".repeat(50)}`);
  console.log("Validation Complete");
  console.log("=".repeat(50));
  console.log(`Total pages:  ${counters.totalPages}`);
  console.log(`Valid pages:  ${counters.validPages}`);
  console.log(`Errors:       ${counters.errorCount}`);
  console.log(`Time:         ${elapsed}s`);
  console.log(
    `\nVALIDATION_RESULT: ${elapsed} ${counters.totalPages} ${counters.validPages} ${counters.errorCount}`
  );
}

validate().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
