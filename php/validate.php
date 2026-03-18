<?php

require __DIR__ . '/validate_core.php';

runValidator(getenv('PHP_BENCHMARK_MODE') === '1');
