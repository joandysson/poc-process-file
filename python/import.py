#!/usr/bin/env python3
"""Wikipedia XML Dump Importer - Streaming parse and bulk insert into MySQL."""

import xml.etree.ElementTree as ET
import mysql.connector
import time
import os
import sys

XML_FILE = "/data/dump.xml"
BATCH_SIZE = 1000

DB_CONFIG = {
    "host": os.environ.get("DB_HOST", "mysql"),
    "user": os.environ.get("DB_USER", "root"),
    "password": os.environ.get("DB_PASS", "root"),
    "database": os.environ.get("DB_NAME", "wikidb"),
    "allow_local_infile": True,
}

INSERT_SQL = """
    INSERT INTO wiki_pages (page_id, title, ns, revision_id, timestamp, model, format, text_content, text_bytes, sha1)
    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
"""


def import_data():
    conn = mysql.connector.connect(**DB_CONFIG)
    cursor = conn.cursor()

    cursor.execute("SET autocommit=0")
    cursor.execute("SET unique_checks=0")
    cursor.execute("SET foreign_key_checks=0")

    batch = []
    total_inserted = 0
    start = time.time()

    context = ET.iterparse(XML_FILE, events=("start", "end"))

    page = {}
    revision = {}
    text_bytes = None
    in_page = False
    in_revision = False
    in_contributor = False

    for event, elem in context:
        tag = elem.tag.split("}")[-1] if "}" in elem.tag else elem.tag

        if event == "start":
            if tag == "page":
                page = {}
                revision = {}
                text_bytes = None
                in_page = True
                in_revision = False
                in_contributor = False
            elif tag == "revision":
                in_revision = True
            elif tag == "contributor":
                in_contributor = True
            elif tag == "text" and in_revision:
                text_bytes = elem.get("bytes")

        elif event == "end":
            if tag == "contributor":
                in_contributor = False
            elif tag == "revision":
                in_revision = False
            elif tag == "page":
                try:
                    page_id = int(page.get("id", 0))
                    title = page.get("title", "")
                    ns = int(page.get("ns", 0))
                    revision_id = int(revision.get("id", 0))
                    timestamp = revision.get("timestamp", "").replace("T", " ").replace("Z", "")
                    model = revision.get("model", "")
                    fmt = revision.get("format", "")
                    text_content = revision.get("text", "")
                    tb = int(text_bytes) if text_bytes else 0
                    sha1 = revision.get("sha1", "")

                    batch.append((page_id, title, ns, revision_id, timestamp, model, fmt, text_content, tb, sha1))

                    if len(batch) >= BATCH_SIZE:
                        cursor.executemany(INSERT_SQL, batch)
                        conn.commit()
                        total_inserted += len(batch)
                        batch = []

                        if total_inserted % 100000 == 0:
                            elapsed = time.time() - start
                            rate = total_inserted / elapsed
                            print(
                                f"[Progress] {total_inserted} rows in {elapsed:.1f}s ({rate:.0f} rows/s)",
                                flush=True,
                            )
                except Exception as e:
                    title = page.get("title", "?")
                    if total_inserted < 100:
                        print(f"[Error] Page '{title}': {e}", flush=True)

                in_page = False
                elem.clear()

            elif not in_contributor:
                text = elem.text
                if in_revision:
                    if tag == "id" and "id" not in revision:
                        revision["id"] = text
                    elif tag == "timestamp":
                        revision["timestamp"] = text
                    elif tag == "model":
                        revision["model"] = text
                    elif tag == "format":
                        revision["format"] = text
                    elif tag == "sha1":
                        revision["sha1"] = text
                    elif tag == "text":
                        revision["text"] = text
                elif in_page:
                    if tag == "title":
                        page["title"] = text
                    elif tag == "ns":
                        page["ns"] = text
                    elif tag == "id" and "id" not in page:
                        page["id"] = text

    # Insert remaining batch
    if batch:
        cursor.executemany(INSERT_SQL, batch)
        conn.commit()
        total_inserted += len(batch)

    cursor.execute("SET unique_checks=1")
    cursor.execute("SET foreign_key_checks=1")
    cursor.execute("SET autocommit=1")

    elapsed = time.time() - start
    cursor.close()
    conn.close()

    print(f"\n{'='*50}")
    print(f"Import Complete")
    print(f"{'='*50}")
    print(f"Total inserted: {total_inserted}")
    print(f"Time:           {elapsed:.2f}s")
    print(f"Rate:           {total_inserted/elapsed:.0f} rows/s")
    print(f"\nINSERT_RESULT: {elapsed:.2f} {total_inserted}")
    sys.stdout.flush()


if __name__ == "__main__":
    import_data()
