<?php

require __DIR__ . '/validate_core.php';

$benchmarkMode = getenv('PHP_BENCHMARK_MODE') === '1';

if (extension_loaded('swoole') && class_exists('Swoole\\Coroutine')) {
    Swoole\Runtime::enableCoroutine();
    Swoole\Coroutine\run(static function () use ($benchmarkMode): void {
        runValidator($benchmarkMode);
    });
    return;
}

runValidator($benchmarkMode);
