<?php

require __DIR__ . '/vendor/autoload.php';
require __DIR__ . '/validate_core.php';

$benchmarkMode = getenv('PHP_BENCHMARK_MODE') === '1';

if (class_exists('Hyperf\\Engine\\Coroutine')) {
    $executed = false;
    Hyperf\Engine\Coroutine::create(static function () use ($benchmarkMode, &$executed): void {
        runValidator($benchmarkMode);
        $executed = true;
    });
    while (!$executed) {
        usleep(1000);
    }
    return;
}

runValidator($benchmarkMode);
