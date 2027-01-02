<?php

namespace App\Services;

use App\Models\Account;
use App\Models\EmailCandidate;
use App\Models\EmailCategorizationRule;
use App\Models\Transaction;
use App\Models\User;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Str;
use Throwable;

/**
 * Auto-categorización en 3 capas (reglas aprendidas -> historial -> Gemini con categorías reales)
 * y auto-contabilización segura en servidor para correos de dominios bancarios/PayPal verificados.
 */
class SmartEmailAutoBooker
{
    private const TRUSTED_BANK_DOMAINS = [
        'qik.do',
        'banreservas.com',
        'banreservas.com.do',
        'popularenlinea.com',
        'bpd.com.do',
        'bhd.com.do',
        'bhdleon.com.do',
    ];

    private const TRUSTED_PAYPAL_DOMAINS = [
        'paypal.com',
        'intl.paypal.com',
        'service.paypal.com',
        'e.paypal.com',
    ];

    public function __construct(
        private GeminiAiService $gemini,
        private DivisaRateService $divisaRates,
    ) {}

    /**
     * Revisa los candidatos pendientes del usuario y contabiliza automáticamente
     * aquellos provenientes de bancos/PayPal oficiales con cuenta identificable.
     */
    public function autoBookForUser(User $user): int
    {
        // Solo auto-contabilizar correos recientes (últimas 72h) para nunca re-inyectar
        // candidatos históricos antiguos que ya fueron conciliados manualmente.
        $candidates = EmailCandidate::query()
            ->with('message')
            ->where('user_id', $user->id)
            ->where('status', 'pending')
            ->whereNull('duplicate_of_id')
            ->where('occurred_at', '>=', now()->subHours(72))
            ->orderBy('occurred_at')
            ->get();

        if ($candidates->isEmpty()) {
            return 0;
        }

        $accounts = Account::query()
            ->where('user_id', $user->id)
            ->where('is_active', true)
            ->get();

        if ($accounts->isEmpty()) {
            return 0;
        }

        $categories = DB::table('categories')
            ->where('user_id', $user->id)
            ->where('is_deleted', 0)
            ->get(['id', 'name', 'type'])
            ->keyBy('id');

        $booked = 0;

        foreach ($candidates as $candidate) {
            if ($this->processCandidate($user, $candidate, $accounts, $categories)) {
                $booked++;
            }
        }

        return $booked;
    }

    /**
     * @param  \Illuminate\Support\Collection<int, Account>  $accounts
     * @param  \Illuminate\Support\Collection<string, object>  $categories
     */
    private function processCandidate(User $user, EmailCandidate $candidate, $accounts, $categories): bool
    {
        $senderDomain = strtolower(trim((string) ($candidate->message?->sender_domain ?? '')));
        $isBank = $this->matchesDomainList($senderDomain, self::TRUSTED_BANK_DOMAINS);
        $isPayPal = $this->matchesDomainList($senderDomain, self::TRUSTED_PAYPAL_DOMAINS);

        if (! $isBank && ! $isPayPal) {
            return false;
        }

        $direction = strtolower((string) $candidate->direction);
        if (! in_array($direction, ['expense', 'income'], true)) {
            return false;
        }

        $rawAmount = abs((int) $candidate->amount);
        if ($rawAmount <= 0) {
            return false;
        }

        $account = $this->resolveAccount($candidate, $accounts, $isPayPal);
        if (! $account) {
            return false;
        }

        $convertedAmount = $this->convertAmountForAccount($rawAmount, (string) $candidate->currency, (string) $account->currency);
        if ($convertedAmount === null || $convertedAmount <= 0) {
            return false;
        }

        $signedAmount = $direction === 'income' ? $convertedAmount : -$convertedAmount;
        $occurredAt = CarbonImmutable::parse($candidate->occurred_at ?? now());
        $rawText = trim(($candidate->subject ?? '').' '.($candidate->message?->subject ?? '').' '.($candidate->message?->snippet ?? ''));
        $externalRef = FinancialEmailExtractor::extractExternalReference($rawText);
        $description = $this->buildDescription($candidate);
        $fingerprint = FinancialEmailExtractor::computeFingerprint(
            $user->id,
            $account->id,
            $signedAmount,
            $description,
            $occurredAt
        );

        // 1. Si hay referencia bancaria/PayPal real (external_ref), manda sobre todo.
        if ($externalRef !== null) {
            $existsByRef = DB::table('transactions')
                ->where('user_id', $user->id)
                ->where('account_id', $account->id)
                ->where('external_ref', $externalRef)
                ->exists();
            if ($existsByRef) {
                $candidate->update(['status' => 'categorized']);

                return false;
            }
        } elseif ($this->alreadyBooked($user->id, $account->id, $signedAmount, $occurredAt, (string) $candidate->currency !== (string) $account->currency)) {
            // 2. Respaldo solo cuando NO hay external_ref.
            $candidate->update(['status' => 'categorized']);

            return false;
        }

        $categoryId = $this->resolveCategoryId($user, $candidate, $categories, $direction);
        $idempotencyKey = 'email-auto:'.$candidate->id;
        $isFx = (string) $candidate->currency !== (string) $account->currency;

        $created = false;

        DB::transaction(function () use ($user, $candidate, $account, $signedAmount, $categoryId, $description, $occurredAt, $idempotencyKey, $externalRef, $fingerprint, $isFx, &$created): void {
            // Bloquear la cuenta evita la carrera con TransactionController::store() cuando
            // la llamada a Gemini tarda segundos y el móvil inserta el mismo cargo entretanto.
            Account::query()
                ->where('user_id', $user->id)
                ->whereKey($account->id)
                ->lockForUpdate()
                ->first();

            $exists = Transaction::query()
                ->where('user_id', $user->id)
                ->where('idempotency_key', $idempotencyKey)
                ->exists();

            if ($exists) {
                $candidate->update(['status' => 'categorized']);

                return;
            }

            if ($externalRef !== null) {
                $existsByRef = DB::table('transactions')
                    ->where('user_id', $user->id)
                    ->where('account_id', $account->id)
                    ->where('external_ref', $externalRef)
                    ->exists();
                if ($existsByRef) {
                    $candidate->update(['status' => 'categorized']);

                    return;
                }
            } elseif ($this->alreadyBooked($user->id, $account->id, $signedAmount, $occurredAt, $isFx)) {
                $candidate->update(['status' => 'categorized']);

                return;
            }

            $now = now()->format('Y-m-d H:i:s');
            DB::table('transactions')->insert([
                'id' => (string) Str::uuid7(),
                'user_id' => $user->id,
                'idempotency_key' => $idempotencyKey,
                'external_ref' => $externalRef,
                'account_id' => $account->id,
                'amount' => $signedAmount,
                'currency' => $account->currency,
                'description' => $description,
                'category_id' => $categoryId,
                'debt_id' => null,
                'occurred_at' => $occurredAt->format('Y-m-d H:i:s'),
                'status' => 'completed',
                'source' => 'email',
                'fingerprint' => $fingerprint,
                'created_at' => $now,
                'updated_at' => $now,
            ]);

            DB::table('accounts')
                ->where('id', $account->id)
                ->where('user_id', $user->id)
                ->update([
                    'balance' => DB::raw("balance + ({$signedAmount})"),
                    'updated_at' => $now,
                ]);

            $candidate->update([
                'status' => 'categorized',
                'category_suggestion' => $categoryId,
            ]);

            $created = true;
        });

        return $created;
    }

    /**
     * @param  \Illuminate\Support\Collection<int, Account>  $accounts
     */
    private function resolveAccount(EmailCandidate $candidate, $accounts, bool $isPayPal): ?Account
    {
        $last4 = trim((string) ($candidate->card_last_four ?? ''));
        if ($last4 !== '') {
            return $accounts->first(static fn (Account $a): bool => trim((string) $a->card_last_four) === $last4);
        }

        if ($isPayPal) {
            return $accounts->first(static fn (Account $a): bool => strcasecmp($a->name, 'PayPal') === 0)
                ?? $accounts->first(static fn (Account $a): bool => stripos($a->name, 'paypal') !== false && strcasecmp($a->currency, 'USD') === 0)
                ?? $accounts->first(static fn (Account $a): bool => stripos($a->name, 'paypal') !== false);
        }

        return null;
    }

    private function convertAmountForAccount(int $amountMinor, string $fromCurrency, string $toCurrency): ?int
    {
        $from = strtoupper(trim($fromCurrency));
        $to = strtoupper(trim($toCurrency));
        if ($from === $to) {
            return $amountMinor;
        }

        try {
            $rates = $this->divisaRates->currentRates();
            $usdToDop = isset($rates['usd']['dop']) ? (float) $rates['usd']['dop'] : null;
            $eurPerUsd = isset($rates['usd']['eur']) ? (float) $rates['usd']['eur'] : null;
            $eurToDop = isset($rates['rates']['EUR']['rate']) ? (float) $rates['rates']['EUR']['rate'] : null;

            $factor = match ("{$from}->{$to}") {
                'USD->DOP' => $usdToDop,
                'DOP->USD' => ($usdToDop && $usdToDop > 0) ? (1.0 / $usdToDop) : null,
                'EUR->DOP' => $eurToDop ?? (($usdToDop && $eurPerUsd && $eurPerUsd > 0) ? ($usdToDop / $eurPerUsd) : null),
                'EUR->USD' => ($eurPerUsd && $eurPerUsd > 0) ? (1.0 / $eurPerUsd) : null,
                'USD->EUR' => $eurPerUsd,
                default => null,
            };

            if ($factor === null || $factor <= 0.0) {
                return null;
            }

            return (int) round($amountMinor * $factor);
        } catch (Throwable $e) {
            Log::warning('SmartEmailAutoBooker currency conversion failed: '.$e->getMessage());

            return null;
        }
    }

    private function alreadyBooked(int $userId, string $accountId, int $signedAmount, CarbonImmutable $occurredAt, bool $isFx): bool
    {
        $from = $occurredAt->subMinutes(120)->format('Y-m-d H:i:s');
        $to = $occurredAt->addMinutes(120)->format('Y-m-d H:i:s');

        $existing = DB::table('transactions')
            ->where('user_id', $userId)
            ->where('account_id', $accountId)
            ->whereBetween('occurred_at', [$from, $to])
            ->get(['amount', 'occurred_at']);

        foreach ($existing as $row) {
            $amt = (int) $row->amount;
            if (($amt < 0) !== ($signedAmount < 0)) {
                continue;
            }
            if ($amt === $signedAmount) {
                return true;
            }
            $minutesApart = abs($occurredAt->diffInMinutes(CarbonImmutable::parse($row->occurred_at)));
            $diffRatio = abs($amt - $signedAmount) / max(1, max(abs($amt), abs($signedAmount)));
            $tolerance = $isFx ? 0.06 : 0.03;
            if ($diffRatio <= $tolerance && $minutesApart <= 60) {
                return true;
            }
        }

        return false;
    }

    /**
     * 3 capas: (1) regla aprendida -> (2) historial del usuario -> (3) reglas RD/VPS -> (4) Gemini + autoaprendizaje.
     *
     * @param  \Illuminate\Support\Collection<string, object>  $categories
     */
    public function resolveCategoryId(User $user, EmailCandidate $candidate, $categories, string $direction): string
    {
        $wantedType = $direction === 'income' ? 'INCOME' : 'EXPENSE';
        $validCategories = $categories->filter(static fn (object $c): bool => $c->type === $wantedType || $c->type === 'BOTH');

        $merchant = trim((string) ($candidate->merchant ?? ''));
        $subject = trim((string) ($candidate->subject ?? $candidate->message?->subject ?? ''));
        $snippet = trim((string) ($candidate->message?->snippet ?? ''));
        $combined = strtolower(trim($merchant.' '.$subject));

        // 1. Regla aprendida explícita
        if ($merchant !== '') {
            $learned = EmailCategorizationRule::query()
                ->where('user_id', $user->id)
                ->whereRaw('LOWER(merchant) = ?', [strtolower($merchant)])
                ->value('category');

            $resolvedLearned = $this->matchCategoryIdentifier($learned, $validCategories);
            if ($resolvedLearned !== null) {
                return $resolvedLearned;
            }
        }

        // 2. Historial de transacciones previas del usuario (ignora cat_otros)
        $merchantToken = $this->primaryToken($merchant !== '' ? $merchant : $subject);
        if ($merchantToken !== null && strlen($merchantToken) >= 4) {
            $historicalCatId = DB::table('transactions')
                ->where('user_id', $user->id)
                ->whereNotNull('category_id')
                ->where('category_id', '!=', 'cat_otros')
                ->whereRaw('LOWER(description) LIKE ?', ['%'.$merchantToken.'%'])
                ->orderByDesc('occurred_at')
                ->value('category_id');

            if ($historicalCatId && $validCategories->has($historicalCatId)) {
                return (string) $historicalCatId;
            }
        }

        // 3. Reglas deterministas rápidas (VPS, Ads, Supermercados RD, Comisiones, Nómina)
        $deterministic = $this->deterministicCategory($combined, $direction, $validCategories);
        if ($deterministic !== null) {
            return $deterministic;
        }

        // 4. Fallback inteligente con Gemini usando las categorías REALES del usuario
        if ($this->gemini->isConfigured()) {
            $categoryMap = $validCategories->mapWithKeys(static fn (object $c): array => [$c->id => $c->name])->all();
            $ai = $this->gemini->classifyEmail($subject !== '' ? $subject : $merchant, $snippet !== '' ? $snippet : $combined, $categoryMap);
            $aiCatId = $this->matchCategoryIdentifier($ai['suggested_category'] ?? null, $validCategories);
            $aiConfidence = (int) ($ai['confidence'] ?? 0);

            if ($aiCatId !== null && $aiCatId !== 'cat_otros' && $aiConfidence >= 80) {
                // Guardar regla aprendida para que la próxima vez sea instantáneo y sin gastar cuota IA
                $ruleMerchant = trim((string) ($ai['merchant'] ?? $merchant));
                if ($ruleMerchant !== '' && strcasecmp($ruleMerchant, 'PayPal') !== 0) {
                    EmailCategorizationRule::query()->updateOrCreate(
                        ['user_id' => $user->id, 'merchant' => $ruleMerchant],
                        ['category' => $aiCatId]
                    );
                }

                return $aiCatId;
            }
        }

        return $validCategories->has('cat_otros')
            ? 'cat_otros'
            : (string) ($validCategories->keys()->first() ?? 'cat_otros');
    }

    /**
     * @param  \Illuminate\Support\Collection<string, object>  $validCategories
     */
    private function deterministicCategory(string $combined, string $direction, $validCategories): ?string
    {
        if ($direction === 'income') {
            if (preg_match('/n[oó]mina|salario|sueldo|quincena|cashback/u', $combined)) {
                return $this->matchCategoryIdentifier('Nomina', $validCategories)
                    ?? $this->matchCategoryIdentifier('cat_salario', $validCategories);
            }

            return null;
        }

        $patterns = [
            '/contabo|hetzner|digitalocean|vultr|linode|ovh|google\s+cloud|\bvps\b|servidor|namecheap|dominio/u' => ['cat_servicio_vps', 'Servicios VPS', 'Servicio de VPS', 'cat_servicios'],
            '/google\s*\*?\s*ads|meta\s+platforms|paypal\s*\*\s*facebook|facebook\s+ads/u' => ['cat_publicidad_ads', 'Publicidad / Ads', 'cat_servicios'],
            '/openai|chatgpt|claude|anthropic|cursor\s+ai/u' => ['IA', 'cat_servicios'],
            '/epic\s+games|steam|playstation|xbox|nintendo/u' => ['Game', 'cat_entretenimiento'],
            '/dgii|comisi[oó]n|atm|claro|altice|edesur|edenorte|edeeste|internet/u' => ['cat_servicios'],
            '/sm\s+nacional|supermercado|nacional|jumbo|sirena|bravo|pola/u' => ['cat_supermercado'],
            '/helados\s+bon|merienda|caf[eé]/u' => ['cat_merienda'],
            '/farmacia|carol|clinica|hospital/u' => ['cat_salud'],
            '/uber|didi|gasolina|total\s+v|shell|combustible|taller/u' => ['cat_transporte'],
            '/spotify|netflix|disney|hbo|tiktok/u' => ['cat_entretenimiento'],
            '/boxpaq|aeropaq|temu|shein/u' => ['cat_compras'],
        ];

        foreach ($patterns as $regex => $targets) {
            if (preg_match($regex, $combined) === 1) {
                foreach ($targets as $target) {
                    $matched = $this->matchCategoryIdentifier($target, $validCategories);
                    if ($matched !== null) {
                        return $matched;
                    }
                }
            }
        }

        return null;
    }

    /**
     * @param  \Illuminate\Support\Collection<string, object>  $validCategories
     */
    private function matchCategoryIdentifier(?string $value, $validCategories): ?string
    {
        if ($value === null || trim($value) === '') {
            return null;
        }
        $clean = trim($value);
        if ($validCategories->has($clean)) {
            return $clean;
        }
        $matchByName = $validCategories->first(static fn (object $c): bool => strcasecmp($c->name, $clean) === 0);

        return $matchByName ? (string) $matchByName->id : null;
    }

    private function primaryToken(string $text): ?string
    {
        $clean = strtolower(trim($text));
        if ($clean === '' || $clean === 'paypal') {
            return null;
        }
        $clean = preg_replace('/^paypal\s*\*\s*/u', '', $clean) ?? $clean;
        $clean = preg_replace('/\b\d{4,}\b/u', '', $clean) ?? $clean;
        $clean = trim(preg_replace('/\s+/u', ' ', $clean) ?? $clean);

        return $clean !== '' ? substr($clean, 0, 24) : null;
    }

    private function buildDescription(EmailCandidate $candidate): string
    {
        $merchant = trim((string) ($candidate->merchant ?? ''));
        $subject = trim((string) ($candidate->subject ?? $candidate->message?->subject ?? ''));
        if ($merchant !== '' && strcasecmp($merchant, 'PayPal') !== 0) {
            return substr($merchant, 0, 200);
        }
        if ($subject !== '') {
            return substr($subject, 0, 200);
        }

        return 'Movimiento bancario';
    }

    /**
     * @param  list<string>  $domains
     */
    private function matchesDomainList(string $senderDomain, array $domains): bool
    {
        if ($senderDomain === '') {
            return false;
        }
        foreach ($domains as $allowed) {
            if ($senderDomain === $allowed || str_ends_with($senderDomain, '.'.$allowed)) {
                return true;
            }
        }

        return false;
    }
}
