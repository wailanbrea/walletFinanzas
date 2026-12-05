<?php

namespace App\Console\Commands;

use App\Services\PayPalSyncService;
use Illuminate\Console\Command;

class SyncPayPalTransactions extends Command
{
    protected $signature = 'paypal:sync {--days=30 : Número de días hacia atrás a consultar (máx 31)}';

    protected $description = 'Sincroniza transacciones recientes de PayPal Business hacia la cuenta configurada';

    public function handle(PayPalSyncService $service): int
    {
        $days = (int) $this->option('days');
        $result = $service->syncRecentTransactions($days);

        $this->info("PayPal sync completado: {$result['imported']} importadas, {$result['skipped']} omitidas.");

        return self::SUCCESS;
    }
}
