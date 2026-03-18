CREATE DATABASE IF NOT EXISTS wikidb;
USE wikidb;

CREATE TABLE IF NOT EXISTS wiki_pages (
    page_id        BIGINT PRIMARY KEY,
    title          TEXT NOT NULL,
    ns             INT NOT NULL,
    revision_id    BIGINT NOT NULL,
    timestamp      DATETIME NOT NULL,
    model          VARCHAR(50) NOT NULL,
    format         VARCHAR(50) NOT NULL,
    text_content   LONGTEXT,
    text_bytes     BIGINT,
    sha1           VARCHAR(64) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
