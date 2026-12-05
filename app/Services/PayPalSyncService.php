<?php

namespace App\Services;

use App\Models\Account;
use App\Models\Transaction;
use App\Models\WalletSyncResource;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;
use RuntimeException;

/**
 * Sincroniza movimientos y balance real de cuentas PayPal Business vía Reporting API.
 */
class PayPalSyncService
{
    public function syncRecentTransactions(?int $days = null): array
    {
        $clientId = (string) config('services.paypal.client_id');
        $clientSecret = (string) config('services.paypal.client_secret');
        $accountId = (string) config('services.paypal.account_id');
        $userId = (int) config('services.paypal.user_id', 1);

        if ($clientId === '' || $clientSecret === '' || $accountId === '') {
            throw new RuntimeException('Faltan credenciales o account_id de PayPal en la configuración.');
        }

        $account = Account::query()
            ->where('user_id', $userId)
            ->whereKey($accountId)
            ->firstOrFail();

        return $this->syncAccount($account, $clientId, $clientSecret, $days);
    }

    /**
     * Sincroniza cualquier cuenta PayPal Business dada (multiusuario / multicuenta).
     */
    public function syncAccount(Account $account, string $clientId, string $clientSecret, ?int $days = null): array
    {
        $baseUrl = config('services.paypal.mode', 'live') === 'sandbox'
            ? 'https://api-m.sandbox.paypal.com'
            : 'https://api-m.paypal.com';

        $accessToken = $this->authenticate($baseUrl, $clientId, $clientSecret);

        $end = CarbonImmutable::now('UTC');
        $cacheKey = "paypal_last_sync:{$account->id}";
        $lastSyncIso = Cache::get($cacheKey);

        if ($days !== null) {
            $start = $end->subDays(max(1, min($days, 31)));
        } elseif (is_string($lastSyncIso) && $lastSyncIso !== '') {
            // Ventana incremental con 24h de solapamiento para capturar cambios de estado (pending -> completed)
            $start = CarbonImmutable::parse($lastSyncIso)->subHours(24);
            if ($start->lt($end->subDays(31))) {
                $start = $end->subDays(31);
            }
        } else {
            $start = $end->subDays(7);
        }

        $page = 1;
        $totalPages = 1;
        $imported = 0;
        $updated = 0;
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
                $outcome = $this->upsertTransaction($account->user_id, $account->id, $entry);
                if ($outcome === 'created') {
                    $imported++;
                } elseif ($outcome === 'updated') {
                    $updated++;
                } else {
                    $skipped++;
                }
            }

            $page++;
        } while ($page <= $totalPages);

        // Consultar balance real en PayPal y conciliar si el endpoint está habilitado
        $realBalanceMinor = $this->fetchRealBalanceMinor($baseUrl, $accessToken, $account->currency, $end);
        $reconciled = false;
        if ($realBalanceMinor !== null) {
            $reconciled = $this->reconcileAccountBalance($account->id, $realBalanceMinor);
        }

        Cache::put($cacheKey, $end->toIso8601String(), now()->addDays(31));

        return [
            'imported' => $imported,
            'updated' => $updated,
            'skipped' => $skipped,
            'real_balance_minor' => $realBalanceMinor,
            'reconciled' => $reconciled,
            'window_start' => $start->toIso8601String(),
            'window_end' => $end->toIso8601String(),
        ];
    }

    /**
     * Convierte un monto decimal en string (ej. "-46.85", "1,200.50") a minor units enteros sin usar float.
     */
    public function parseSignedMinorUnits(string $value): ?int
    {
        $trimmed = trim(str_replace([' ', ','], '', $value));
        if ($trimmed === '') {
            return null;
        }

        $sign = 1;
        if (str_starts_with($trimmed, '-')) {
            $sign = -1;
            $trimmed = substr($trimmed, 1);
        } elseif (str_starts_with($trimmed, '+')) {
            $trimmed = substr($trimmed, 1);
        }

        if (! preg_match('/^(\d+)(?:\.(\d+))?$/', $trimmed, $matches)) {
            return null;
        }

        $whole = $matches[1];
        $fraction = $matches[2] ?? '00';
        $decimals = substr(str_pad($fraction, 2, '0'), 0, 2);

        if (strlen($whole) > 12) {
            return null;
        }

        return $sign * (((int) $whole * 100) + (int) $decimals);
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

    private function fetchRealBalanceMinor(string $baseUrl, string $accessToken, string $currency, CarbonImmutable $asOf): ?int
    {
        $response = Http::withToken($accessToken)
            ->acceptJson()
            ->timeout(15)
            ->get("{$baseUrl}/v1/reporting/balances", [
                'currency_code' => $currency,
                'as_of_time' => $asOf->format('Y-m-d\TH:i:s\Z'),
            ]);

        if ($response->status() === 404 || $response->status() === 403) {
            Log::info('PayPal /v1/reporting/balances no disponible para esta cuenta/región', [
                'status' => $response->status(),
            ]);
            return null;
        }

        if (! $response->successful()) {
            Log::warning('Error consultando balance real en PayPal', [
                'status' => $response->status(),
            ]);
            return null;
        }

        $balances = $response->json('balances') ?? [];
        foreach ($balances as $bal) {
            if (strtoupper((string) ($bal['currency'] ?? '')) !== strtoupper($currency)) {
                continue;
            }
            $raw = (string) ($bal['available_balance']['value'] ?? $bal['total_balance']['value'] ?? '');
            if ($raw !== '') {
                return $this->parseSignedMinorUnits($raw);
            }
        }

        return null;
    }

    private function reconcileAccountBalance(string $accountId, int $realBalanceMinor): bool
    {
        return DB::transaction(function () use ($accountId, $realBalanceMinor): bool {
            $account = Account::query()->whereKey($accountId)->lockForUpdate()->firstOrFail();
            if ((int) $account->balance === $realBalanceMinor) {
                return false;
            }

            $sumCompleted = (int) Transaction::query()
                ->where('account_id', $account->id)
                ->where('status', 'completed')
                ->sum('amount');

            $account->balance = $realBalanceMinor;
            $account->opening_balance = $realBalanceMinor - $sumCompleted;
            $account->save();

            return true;
        });
    }

    private function upsertTransaction(int $userId, string $accountId, array $entry): string
    {
        $info = $entry['transaction_info'] ?? [];
        $txId = (string) ($info['transaction_id'] ?? '');
        $paypalStatus = strtoupper((string) ($info['transaction_status'] ?? ''));

        if ($txId === '') {
            return 'skipped';
        }

        $mappedStatus = match ($paypalStatus) {
            'S' => 'completed',
            'P' => 'pending',
            'V', 'D' => 'cancelled',
            default => null,
        };

        if ($mappedStatus === null) {
            return 'skipped';
        }

        // Eventos T0300 (General Card Deposit / fondeo desde tarjeta externa como Qik) no alteran el saldo propio como ingreso real
        $eventCode = strtoupper((string) ($info['transaction_event_code'] ?? ''));
        if ($eventCode === 'T0300') {
            return 'skipped';
        }

        $amountInfo = $info['transaction_amount'] ?? [];
        $currency = strtoupper((string) ($amountInfo['currency_code'] ?? 'USD'));
        $grossMinor = $this->parseSignedMinorUnits((string) ($amountInfo['value'] ?? ''));
        if ($grossMinor === null) {
            return 'skipped';
        }

        $feeInfo = $info['fee_amount'] ?? [];
        $feeMinor = 0;
        if (! empty($feeInfo['value']) && strtoupper((string) ($feeInfo['currency_code'] ?? $currency)) === $currency) {
            $parsedFee = $this->parseSignedMinorUnits((string) $feeInfo['value']);
            if ($parsedFee !== null) {
                $feeMinor = $parsedFee;
            }
        }

        $netMinor = $grossMinor + $feeMinor;
        if ($netMinor === 0) {
            return 'skipped';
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

        $categoryId = $this->resolveCategoryId($userId, $netMinor, $description);

        return DB::transaction(function () use (
            $userId,
            $accountId,
            $idempotencyKey,
            $netMinor,
            $currency,
            $description,
            $categoryId,
            $occurredAt,
            $mappedStatus
        ): string {
            $account = Account::query()
                ->where('user_id', $userId)
                ->whereKey($accountId)
                ->lockForUpdate()
                ->firstOrFail();

            if ($account->currency !== $currency) {
                return 'skipped';
            }

            /** @var Transaction|null $existing */
            $existing = Transaction::query()
                ->where('user_id', $userId)
                ->where('idempotency_key', $idempotencyKey)
                ->lockForUpdate()
                ->first();

            if ($existing) {
                if ($existing->status === $mappedStatus && $existing->amount === $netMinor) {
                    return 'skipped';
                }

                $wasCompleted = $existing->status === 'completed';
                $willBeCompleted = $mappedStatus === 'completed';
                $oldAmount = (int) $existing->amount;

                $existing->amount = $netMinor;
                $existing->status = $mappedStatus;
                $existing->save();

                $balanceDelta = 0;
                if ($wasCompleted && ! $willBeCompleted) {
                    $balanceDelta -= $oldAmount;
                } elseif (! $wasCompleted && $willBeCompleted) {
                    $balanceDelta += $netMinor;
                } elseif ($wasCompleted && $willBeCompleted && $oldAmount !== $netMinor) {
                    $balanceDelta += ($netMinor - $oldAmount);
                }

                if ($balanceDelta !== 0) {
                    $account->increment('balance', $balanceDelta);
                }

                return 'updated';
            }

            // Deduplicación contra movimientos ya importados manualmente o vía correo en la misma cuenta (±48h y mismo monto)
            $duplicateFromEmailOrManual = Transaction::query()
                ->where('user_id', $userId)
                ->where('account_id', $account->id)
                ->where('amount', $netMinor)
                ->whereBetween('occurred_at', [$occurredAt->subHours(48), $occurredAt->addHours(48)])
                ->exists();

            if ($duplicateFromEmailOrManual) {
                return 'skipped';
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
                'status' => $mappedStatus,
            ]);

            if ($mappedStatus === 'completed') {
                $account->increment('balance', $netMinor);
            }

            return 'created';
        });
    }

    private function resolveCategoryId(int $userId, int $netMinor, string $description): ?string
    {
        $text = mb_strtolower($description);

        $candidateId = match (true) {
            $netMinor > 0 && preg_match('/\b(keylashop|bsolutions|salario|nomina|nómina|honorarios|pago|btm)\b/iu', $text) === 1 => 'cat_salario',
            $netMinor > 0 => 'cat_otros',
            preg_match('/\b(spotify|netflix|hbo|disney|epic games|steam|juego|cine)\b/iu', $text) === 1 => 'cat_entretenimiento',
            preg_match('/\b(contabo|openai|chatgpt|google cloud|aws|digitalocean|cloudflare|hosting|servidor|dominio)\b/iu', $text) === 1 => 'cat_servicios',
            preg_match('/\b(uber|didi|indriver|taxi)\b/iu', $text) === 1 => 'cat_transporte',
            preg_match('/\b(amazon|aliexpress|temu|shein|ebay|apple)\b/iu', $text) === 1 => 'cat_compras',
            preg_match('/\b(transferencia|retiro|withdraw|bank)\b/iu', $text) === 1 => 'cat_transferencias',
            default => 'cat_otros',
        };

        $exists = (new WalletSyncResource)->setTable('categories')->newQuery()
            ->where('user_id', $userId)
            ->whereKey($candidateId)
            ->where('is_deleted', false)
            ->exists();

        return $exists ? $candidateId : null;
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
