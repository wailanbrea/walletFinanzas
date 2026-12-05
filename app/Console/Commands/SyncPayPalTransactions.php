<?php

namespace App\Console\Commands;

use App\Services\PayPalSyncService;
use Illuminate\Console\Command;

class SyncPayPalTransactions extends Command
{
    protected $signature = 'paypal:sync {--days= : Número de días hacia atrás a consultar (por defecto incremental)}';

    protected $description = 'Sincroniza transacciones recientes y balance real de PayPal Business hacia la cuenta configurada';

    public function handle(PayPalSyncService $service): int
    {
        $daysOption = $this->option('days');
        $days = $daysOption !== null ? (int) $daysOption : null;
        $result = $service->syncRecentTransactions($days);

        $this->info(sprintf(
            'PayPal sync completado: %d importadas, %d actualizadas, %d vinculadas, %d omitidas, balance conciliado: %s.',
            $result['imported'],
            $result['updated'],
            $result['linked'],
            $result['skipped'],
            $result['reconciled'] ? 'sí' : 'no'
        ));

        return self::SUCCESS;
    }
}
