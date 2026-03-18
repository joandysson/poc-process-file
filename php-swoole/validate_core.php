<?php

function runValidator(bool $benchmarkMode): void
{
    $xmlFile = '/data/dump.xml';

    $totalPages = 0;
    $validPages = 0;
    $errorCount = 0;
    $errorsSample = [];

    $start = microtime(true);

    $reader = new XMLReader();
    $reader->open($xmlFile);

    $pageTitle = null;
    $pageNs = null;
    $pageId = null;
    $revisionId = null;
    $revisionTimestamp = null;
    $revisionModel = null;
    $revisionFormat = null;
    $revisionSha1 = null;
    $textBytes = null;
    $inRevision = false;
    $inContributor = false;
    $currentTag = '';
    $revisionHasText = false;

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
                $revisionHasText = true;
            } elseif ($tag === 'page') {
                $pageTitle = null;
                $pageNs = null;
                $pageId = null;
                $revisionId = null;
                $revisionTimestamp = null;
                $revisionModel = null;
                $revisionFormat = null;
                $revisionSha1 = null;
                $textBytes = null;
                $inRevision = false;
                $inContributor = false;
                $revisionHasText = false;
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
                            if ($revisionId === null) {
                                $revisionId = $text;
                            }
                            break;
                        case 'timestamp':
                            $revisionTimestamp = $text;
                            break;
                        case 'model':
                            $revisionModel = $text;
                            break;
                        case 'format':
                            $revisionFormat = $text;
                            break;
                        case 'sha1':
                            $revisionSha1 = $text;
                            break;
                    }
                } else {
                    switch ($currentTag) {
                        case 'title':
                            $pageTitle = ($pageTitle ?? '') . $text;
                            break;
                        case 'ns':
                            $pageNs = $text;
                            break;
                        case 'id':
                            $pageId = $text;
                            break;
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
                $totalPages++;
                $hasErrors = false;
                $missing = [];
                $typeErrors = [];

                if ($benchmarkMode) {
                    if ($pageTitle === null || $pageNs === null || $pageId === null ||
                        $revisionId === null || $revisionTimestamp === null ||
                        $revisionModel === null || $revisionFormat === null ||
                        $revisionSha1 === null || !$revisionHasText) {
                        $hasErrors = true;
                    }

                    if (!$hasErrors && $pageId !== null && !is_numeric($pageId)) {
                        $hasErrors = true;
                    }
                    if (!$hasErrors && $pageNs !== null && !is_numeric($pageNs)) {
                        $hasErrors = true;
                    }
                    if (!$hasErrors && $revisionId !== null && !is_numeric($revisionId)) {
                        $hasErrors = true;
                    }
                    if (!$hasErrors && $textBytes !== null && !is_numeric($textBytes)) {
                        $hasErrors = true;
                    }
                } else {
                    if ($pageTitle === null) {
                        $missing[] = 'page.title';
                    }
                    if ($pageNs === null) {
                        $missing[] = 'page.ns';
                    }
                    if ($pageId === null) {
                        $missing[] = 'page.id';
                    }
                    if ($revisionId === null) {
                        $missing[] = 'revision.id';
                    }
                    if ($revisionTimestamp === null) {
                        $missing[] = 'revision.timestamp';
                    }
                    if ($revisionModel === null) {
                        $missing[] = 'revision.model';
                    }
                    if ($revisionFormat === null) {
                        $missing[] = 'revision.format';
                    }
                    if ($revisionSha1 === null) {
                        $missing[] = 'revision.sha1';
                    }
                    if (!$revisionHasText) {
                        $missing[] = 'revision.text';
                    }

                    if ($pageId !== null && !is_numeric($pageId)) {
                        $typeErrors[] = 'page.id not integer';
                    }
                    if ($pageNs !== null && !is_numeric($pageNs)) {
                        $typeErrors[] = 'page.ns not integer';
                    }
                    if ($revisionId !== null && !is_numeric($revisionId)) {
                        $typeErrors[] = 'revision.id not integer';
                    }
                    if ($textBytes !== null && !is_numeric($textBytes)) {
                        $typeErrors[] = 'text.bytes not integer';
                    }

                    $hasErrors = count($missing) > 0 || count($typeErrors) > 0;
                }

                if ($hasErrors) {
                    $errorCount++;
                    if (!$benchmarkMode && count($errorsSample) < 10) {
                        $title = $pageTitle ?? '?';
                        $errorsSample[] = "  Page '$title': missing=[" . implode(',', $missing) . "], type_errors=[" . implode(',', $typeErrors) . "]";
                    }
                } else {
                    $validPages++;
                }

                if ($totalPages % 100000 === 0) {
                    $elapsed = microtime(true) - $start;
                    printf(
                        "[Progress] %d pages processed in %.1fs (valid=%d, errors=%d)\n",
                        $totalPages,
                        $elapsed,
                        $validPages,
                        $errorCount
                    );
                    flush();
                }
            }

            $currentTag = '';
        }
    }

    $reader->close();

    $elapsed = microtime(true) - $start;

    echo "\n" . str_repeat('=', 50) . "\n";
    echo "Validation Complete\n";
    echo str_repeat('=', 50) . "\n";
    printf("Total pages:  %d\n", $totalPages);
    printf("Valid pages:  %d\n", $validPages);
    printf("Errors:       %d\n", $errorCount);
    printf("Time:         %.2fs\n", $elapsed);
    if (count($errorsSample) > 0) {
        echo "\nSample errors:\n";
        foreach ($errorsSample as $e) {
            echo "$e\n";
        }
    }
    printf("\nVALIDATION_RESULT: %.2f %d %d %d\n", $elapsed, $totalPages, $validPages, $errorCount);
    flush();
}
