<?php

namespace App\Services;

use App\Models\Account;
use App\Models\Transaction;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Str;
use RuntimeException;

/**
 * Sincroniza movimientos de la cuenta empresarial PayPal Business hacia la cuenta configurada.
 */
class PayPalSyncService
{
    public function syncRecentTransactions(int $days = 30): array
    {
        $clientId = (string) config('services.paypal.client_id');
        $clientSecret = (string) config('services.paypal.client_secret');
        $accountId = (string) config('services.paypal.account_id');
        $userId = (int) config('services.paypal.user_id', 1);

        if ($clientId === '' || $clientSecret === '' || $accountId === '') {
            throw new RuntimeException('Faltan credenciales o account_id de PayPal en la configuración.');
        }

        $baseUrl = config('services.paypal.mode', 'live') === 'sandbox'
            ? 'https://api-m.sandbox.paypal.com'
            : 'https://api-m.paypal.com';

        $accessToken = $this->authenticate($baseUrl, $clientId, $clientSecret);

        $end = CarbonImmutable::now('UTC');
        $start = $end->subDays(max(1, min($days, 31)));

        $page = 1;
        $totalPages = 1;
        $imported = 0;
        $skipped = 0;

        do {
            $response = Http::withToken($accessToken)
                ->acceptJson()
                ->timeout(20)
                ->get("{$baseUrl}/v1/reporting/transactions", [
                    'start_date' => $start->format('Y-m-d\TH:i:s\Z'),
                    'end_date' => $end->format('Y-m-d\TH:i:s\Z'),
                    'fields' => 'all',
                    'page_size' => 100,
                    'page' => $page,
                ]);

            if (! $response->successful()) {
                throw new RuntimeException('Error consultando PayPal Reporting API: ' . $response->status() . ' ' . $response->body());
            }

            $payload = $response->json();
            $totalPages = max(1, (int) ($payload['total_pages'] ?? 1));
            $details = $payload['transaction_details'] ?? [];

            foreach ($details as $entry) {
                $wasImported = $this->upsertTransaction($userId, $accountId, $entry);
                if ($wasImported) {
                    $imported++;
                } else {
                    $skipped++;
                }
            }

            $page++;
        } while ($page <= $totalPages);

        return [
            'imported' => $imported,
            'skipped' => $skipped,
            'window_start' => $start->toIso8601String(),
            'window_end' => $end->toIso8601String(),
        ];
    }

    private function authenticate(string $baseUrl, string $clientId, string $clientSecret): string
    {
        $response = Http::withBasicAuth($clientId, $clientSecret)
            ->asForm()
            ->acceptJson()
            ->timeout(15)
            ->post("{$baseUrl}/v1/oauth2/token", [
                'grant_type' => 'client_credentials',
            ]);

        if (! $response->successful() || ! $response->json('access_token')) {
            throw new RuntimeException('No se pudo autenticar con PayPal OAuth: ' . $response->status());
        }

        return (string) $response->json('access_token');
    }

    private function upsertTransaction(int $userId, string $accountId, array $entry): bool
    {
        $info = $entry['transaction_info'] ?? [];
        $txId = (string) ($info['transaction_id'] ?? '');
        $status = (string) ($info['transaction_status'] ?? '');

        // Solo movimientos completados ('S' = Success)
        if ($txId === '' || $status !== 'S') {
            return false;
        }

        $amountInfo = $info['transaction_amount'] ?? [];
        $currency = strtoupper((string) ($amountInfo['currency_code'] ?? 'USD'));
        $grossMinor = (int) round(((float) ($amountInfo['value'] ?? 0)) * 100);

        $feeInfo = $info['fee_amount'] ?? [];
        $feeMinor = 0;
        if (! empty($feeInfo['value']) && strtoupper((string) ($feeInfo['currency_code'] ?? $currency)) === $currency) {
            $feeMinor = (int) round(((float) $feeInfo['value']) * 100);
        }

        // PayPal reporta transaction_amount con signo (+ ingreso, - egreso) y fee_amount negativo cuando aplica comisión.
        $netMinor = $grossMinor + $feeMinor;
        if ($netMinor === 0) {
            return false;
        }

        $idempotencyKey = $this->deterministicUuid("paypal:{$txId}");
        $occurredAt = CarbonImmutable::parse($info['transaction_initiation_date'] ?? 'now')->utc();

        $payerName = trim((string) (
            ($entry['payer_info']['payer_name']['alternate_full_name'] ?? '')
            ?: trim(($entry['payer_info']['payer_name']['given_name'] ?? '') . ' ' . ($entry['payer_info']['payer_name']['surname'] ?? ''))
            ?: ($entry['payer_info']['email_address'] ?? '')
        ));

        $subject = trim((string) ($info['transaction_subject'] ?? $info['transaction_note'] ?? ''));
        $description = collect([$payerName, $subject])->filter()->implode(' - ');
        if ($description === '') {
            $description = $netMinor > 0 ? "Ingreso PayPal ({$txId})" : "Pago PayPal ({$txId})";
        }

        $categoryId = $netMinor > 0 ? 'cat_salario' : 'cat_servicios';

        return DB::transaction(function () use ($userId, $accountId, $idempotencyKey, $netMinor, $currency, $description, $categoryId, $occurredAt): bool {
            $account = Account::query()
                ->where('user_id', $userId)
                ->whereKey($accountId)
                ->lockForUpdate()
                ->firstOrFail();

            if ($account->currency !== $currency) {
                return false;
            }

            $exists = Transaction::query()
                ->where('user_id', $userId)
                ->where('idempotency_key', $idempotencyKey)
                ->exists();

            if ($exists) {
                return false;
            }

            Transaction::create([
                'id' => (string) Str::uuid(),
                'user_id' => $userId,
                'idempotency_key' => $idempotencyKey,
                'account_id' => $account->id,
                'amount' => $netMinor,
                'currency' => $currency,
                'description' => mb_substr($description, 0, 500),
                'category_id' => $categoryId,
                'occurred_at' => $occurredAt,
                'status' => 'completed',
            ]);

            $account->increment('balance', $netMinor);

            return true;
        });
    }

    private function deterministicUuid(string $seed): string
    {
        $hash = md5($seed);
        return sprintf(
            '%s-%s-4%s-%x%s-%s',
            substr($hash, 0, 8),
            substr($hash, 8, 4),
            substr($hash, 13, 3),
            (hexdec(substr($hash, 16, 1)) & 0x3) | 0x8,
            substr($hash, 17, 3),
            substr($hash, 20, 12)
        );
    }
}
