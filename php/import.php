<?php
/**
 * Wikipedia XML Dump Importer - PHP
 * Streaming XMLReader + PDO batch insert.
 */

$xmlFile = '/data/dump.xml';
$batchSize = 1000;

$dbHost = getenv('DB_HOST') ?: 'mysql';
$dbUser = getenv('DB_USER') ?: 'root';
$dbPass = getenv('DB_PASS') ?: 'root';
$dbName = getenv('DB_NAME') ?: 'wikidb';

$dsn = "mysql:host=$dbHost;dbname=$dbName;charset=utf8mb4";
$pdo = new PDO($dsn, $dbUser, $dbPass, [
    PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
]);

$pdo->exec("SET autocommit=0");
$pdo->exec("SET unique_checks=0");
$pdo->exec("SET foreign_key_checks=0");

$batch = [];
$totalInserted = 0;
$start = microtime(true);

$reader = new XMLReader();
$reader->open($xmlFile);

$currentPage = [];
$currentRevision = [];
$textBytes = null;
$inRevision = false;
$inContributor = false;
$currentTag = '';

function flushBatch(PDO $pdo, array &$batch, int &$totalInserted, float $start): void {
    if (empty($batch)) return;

    $placeholders = implode(',', array_fill(0, count($batch), '(?,?,?,?,?,?,?,?,?,?)'));
    $sql = "INSERT INTO wiki_pages (page_id, title, ns, revision_id, timestamp, model, format, text_content, text_bytes, sha1) VALUES $placeholders";

    $vals = [];
    foreach ($batch as $row) {
        foreach ($row as $v) {
            $vals[] = $v;
        }
    }

    try {
        $stmt = $pdo->prepare($sql);
        $stmt->execute($vals);
        $pdo->exec("COMMIT");
        $totalInserted += count($batch);

        if ($totalInserted % 100000 === 0) {
            $elapsed = microtime(true) - $start;
            $rate = $totalInserted / $elapsed;
            printf("[Progress] %d rows in %.1fs (%.0f rows/s)\n", $totalInserted, $elapsed, $rate);
            flush();
        }
    } catch (Exception $e) {
        fprintf(STDERR, "[Error] Batch insert: %s\n", $e->getMessage());
    }

    $batch = [];
}

while ($reader->read()) {
    if ($reader->nodeType === XMLReader::ELEMENT) {
        $tag = $reader->localName;
        $currentTag = $tag;

        if ($tag === 'revision') {
            $inRevision = true;
        } elseif ($tag === 'contributor') {
            $inContributor = true;
        } elseif ($tag === 'text') {
            $textBytes = $reader->getAttribute('bytes');
        } elseif ($tag === 'page') {
            $currentPage = [];
            $currentRevision = [];
            $textBytes = null;
            $inRevision = false;
            $inContributor = false;
        }

        if ($reader->isEmptyElement) {
            $currentTag = '';
        }
    } elseif ($reader->nodeType === XMLReader::TEXT || $reader->nodeType === XMLReader::CDATA) {
        $text = $reader->value;

        if (!$inContributor) {
            if ($inRevision) {
                switch ($currentTag) {
                    case 'id':
                        if (!isset($currentRevision['id'])) $currentRevision['id'] = $text;
                        break;
                    case 'timestamp': $currentRevision['timestamp'] = $text; break;
                    case 'model': $currentRevision['model'] = $text; break;
                    case 'format': $currentRevision['format'] = $text; break;
                    case 'sha1': $currentRevision['sha1'] = $text; break;
                    case 'text': $currentRevision['text'] = ($currentRevision['text'] ?? '') . $text; break;
                }
            } else {
                switch ($currentTag) {
                    case 'title': $currentPage['title'] = ($currentPage['title'] ?? '') . $text; break;
                    case 'ns': $currentPage['ns'] = $text; break;
                    case 'id': $currentPage['id'] = $text; break;
                }
            }
        }
    } elseif ($reader->nodeType === XMLReader::END_ELEMENT) {
        $tag = $reader->localName;

        if ($tag === 'contributor') {
            $inContributor = false;
        } elseif ($tag === 'revision') {
            $inRevision = false;
        } elseif ($tag === 'page') {
            $pageId = intval($currentPage['id'] ?? 0);
            $title = $currentPage['title'] ?? '';
            $ns = intval($currentPage['ns'] ?? 0);
            $revisionId = intval($currentRevision['id'] ?? 0);
            $timestamp = str_replace(['T', 'Z'], [' ', ''], $currentRevision['timestamp'] ?? '');
            $model = $currentRevision['model'] ?? '';
            $format = $currentRevision['format'] ?? '';
            $textContent = $currentRevision['text'] ?? '';
            $tb = intval($textBytes ?? 0);
            $sha1 = $currentRevision['sha1'] ?? '';

            $batch[] = [$pageId, $title, $ns, $revisionId, $timestamp, $model, $format, $textContent, $tb, $sha1];

            if (count($batch) >= $batchSize) {
                flushBatch($pdo, $batch, $totalInserted, $start);
            }
        }

        $currentTag = '';
    }
}

flushBatch($pdo, $batch, $totalInserted, $start);

$reader->close();

$pdo->exec("SET unique_checks=1");
$pdo->exec("SET foreign_key_checks=1");
$pdo->exec("SET autocommit=1");

$elapsed = microtime(true) - $start;
$rate = $totalInserted / $elapsed;

echo "\n" . str_repeat('=', 50) . "\n";
echo "Import Complete\n";
echo str_repeat('=', 50) . "\n";
printf("Total inserted: %d\n", $totalInserted);
printf("Time:           %.2fs\n", $elapsed);
printf("Rate:           %.0f rows/s\n", $rate);
printf("\nINSERT_RESULT: %.2f %d\n", $elapsed, $totalInserted);
flush();
