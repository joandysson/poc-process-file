#!/usr/bin/env python3
"""Wikipedia XML Dump Validator - specialized scanning over <page> blocks."""

import os
import sys
import time

XML_FILE = "/data/dump.xml"
BUFFER_SIZE_BYTES = max(8192, int(os.getenv("VALIDATOR_BUFFER_MB", "8")) * 1024 * 1024)
PROGRESS_INTERVAL = 100000

PAGE_START = b"<page>"
PAGE_END = b"</page>"
REVISION_START = b"<revision>"
REVISION_END = b"</revision>"
TITLE_START = b"<title>"
TITLE_END = b"</title>"
NS_START = b"<ns>"
NS_END = b"</ns>"
ID_START = b"<id>"
ID_END = b"</id>"
TIMESTAMP_START = b"<timestamp>"
TIMESTAMP_END = b"</timestamp>"
MODEL_START = b"<model>"
MODEL_END = b"</model>"
FORMAT_START = b"<format>"
FORMAT_END = b"</format>"
SHA1_START = b"<sha1>"
SHA1_END = b"</sha1>"
TEXT_START = b"<text"
CONTRIBUTOR_START = b"<contributor>"
PARENT_ID_START = b"<parentid>"
BYTES_ATTR = b'bytes="'


def is_digits(buffer, start, end):
    if end <= start:
        return False
    for idx in range(start, end):
        value = buffer[idx]
        if value < 48 or value > 57:
            return False
    return True


def slice_between(buffer, start_pos, end_pos, start_tag, end_tag):
    start = buffer.find(start_tag, start_pos, end_pos)
    if start == -1:
        return -1, -1
    content_start = start + len(start_tag)
    content_end = buffer.find(end_tag, content_start, end_pos)
    if content_end == -1:
        return -1, -1
    return content_start, content_end


def first_page_id(buffer, page_start, revision_start):
    header_end = revision_start if revision_start != -1 else len(buffer)
    return slice_between(buffer, page_start, header_end, ID_START, ID_END)


def first_revision_id(buffer, revision_start, revision_end):
    limit = revision_end
    contributor_pos = buffer.find(CONTRIBUTOR_START, revision_start, revision_end)
    parentid_pos = buffer.find(PARENT_ID_START, revision_start, revision_end)
    if contributor_pos != -1 and contributor_pos < limit:
        limit = contributor_pos
    if parentid_pos != -1 and parentid_pos < limit:
        limit = parentid_pos
    return slice_between(buffer, revision_start, limit, ID_START, ID_END)


def has_valid_text_tag(buffer, revision_start, revision_end):
    start = buffer.find(TEXT_START, revision_start, revision_end)
    if start == -1:
        return False
    tag_end = buffer.find(b">", start, revision_end)
    if tag_end == -1:
        return False
    attr_pos = buffer.find(BYTES_ATTR, start, tag_end)
    if attr_pos == -1:
        return True
    value_start = attr_pos + len(BYTES_ATTR)
    value_end = buffer.find(b'"', value_start, tag_end)
    if value_end == -1:
        return False
    return is_digits(buffer, value_start, value_end)


def validate_page(buffer, page_start, page_end):
    revision_start = buffer.find(REVISION_START, page_start, page_end)
    if revision_start == -1:
        return False
    revision_end_tag = buffer.find(REVISION_END, revision_start, page_end)
    if revision_end_tag == -1:
        return False
    revision_end = revision_end_tag + len(REVISION_END)

    title_start, title_end = slice_between(buffer, page_start, revision_start, TITLE_START, TITLE_END)
    if title_start == -1 or title_end == title_start:
        return False

    ns_start, ns_end = slice_between(buffer, page_start, revision_start, NS_START, NS_END)
    if ns_start == -1 or not is_digits(buffer, ns_start, ns_end):
        return False

    page_id_start, page_id_end = first_page_id(buffer, page_start, revision_start)
    if page_id_start == -1 or not is_digits(buffer, page_id_start, page_id_end):
        return False

    revision_id_start, revision_id_end = first_revision_id(buffer, revision_start, revision_end)
    if revision_id_start == -1 or not is_digits(buffer, revision_id_start, revision_id_end):
        return False

    timestamp_start, timestamp_end = slice_between(
        buffer, revision_start, revision_end, TIMESTAMP_START, TIMESTAMP_END
    )
    if timestamp_start == -1 or timestamp_end == timestamp_start:
        return False

    model_start, model_end = slice_between(buffer, revision_start, revision_end, MODEL_START, MODEL_END)
    if model_start == -1 or model_end == model_start:
        return False

    format_start, format_end = slice_between(buffer, revision_start, revision_end, FORMAT_START, FORMAT_END)
    if format_start == -1 or format_end == format_start:
        return False

    sha1_start, sha1_end = slice_between(buffer, revision_start, revision_end, SHA1_START, SHA1_END)
    if sha1_start == -1 or sha1_end == sha1_start:
        return False

    return has_valid_text_tag(buffer, revision_start, revision_end)


def process_chunk(carry, chunk, counters, start_time):
    carry.extend(chunk)
    consumed = 0

    while True:
        page_start = carry.find(PAGE_START, consumed)
        if page_start == -1:
            tail_start = max(consumed, len(carry) - len(PAGE_START))
            return bytearray(carry[tail_start:])

        page_end_tag = carry.find(PAGE_END, page_start)
        if page_end_tag == -1:
            return bytearray(carry[page_start:])

        page_end = page_end_tag + len(PAGE_END)
        counters["total_pages"] += 1
        if validate_page(carry, page_start, page_end):
            counters["valid_pages"] += 1
        else:
            counters["error_count"] += 1

        if counters["total_pages"] % PROGRESS_INTERVAL == 0:
            elapsed = time.time() - start_time
            print(
                f"[Progress] {counters['total_pages']} pages processed in {elapsed:.1f}s "
                f"(valid={counters['valid_pages']}, errors={counters['error_count']})",
                flush=True,
            )

        consumed = page_end


def validate():
    counters = {
        "total_pages": 0,
        "valid_pages": 0,
        "error_count": 0,
    }
    start_time = time.time()
    carry = bytearray()

    with open(XML_FILE, "rb", buffering=BUFFER_SIZE_BYTES) as xml_stream:
        while True:
            chunk = xml_stream.read(BUFFER_SIZE_BYTES)
            if not chunk:
                break
            carry = process_chunk(carry, chunk, counters, start_time)

    elapsed = time.time() - start_time

    print(f"\n{'=' * 50}")
    print("Validation Complete")
    print(f"{'=' * 50}")
    print(f"Total pages:  {counters['total_pages']}")
    print(f"Valid pages:  {counters['valid_pages']}")
    print(f"Errors:       {counters['error_count']}")
    print(f"Time:         {elapsed:.2f}s")
    print(
        f"\nVALIDATION_RESULT: {elapsed:.2f} {counters['total_pages']} "
        f"{counters['valid_pages']} {counters['error_count']}"
    )
    sys.stdout.flush()


if __name__ == "__main__":
    validate()
