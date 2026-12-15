<?php

namespace App\Services;

use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use RuntimeException;

class DivisaRateService
{
    private const CACHE_KEY = 'divisa.exchange_rates.v1';

    /**
     * Fetch current USD & EUR reference rates against DOP from Divisa.do,
     * cached server-side to stay well within the daily quota.
     *
     * @return array<string, mixed>
     */
    public function currentRates(bool $forceRefresh = false): array
    {
        $ttl = max(60, (int) config('services.divisa.cache_ttl_seconds', 3600));

        if ($forceRefresh) {
            Cache::forget(self::CACHE_KEY);
        }

        return Cache::remember(self::CACHE_KEY, $ttl, fn (): array => $this->fetchFromDivisa());
    }

    /**
     * @return array<string, mixed>
     */
    private function fetchFromDivisa(): array
    {
        $baseUrl = rtrim((string) config('services.divisa.base_url', 'https://api.divisa.do'), '/');
        $apiKey = trim((string) config('services.divisa.api_key', ''));

        $headers = ['Accept' => 'application/json'];
        if ($apiKey !== '') {
            $headers['Authorization'] = 'Bearer '.$apiKey;
        }

        $usdResponse = Http::withHeaders($headers)
            ->timeout(8)
            ->get($baseUrl.'/v1/rates', [
                'currency' => 'USD',
                'freshness' => 'current',
                'kind' => 'reference',
                'limit' => 5,
            ]);

        if (! $usdResponse->successful()) {
            throw new RuntimeException('No se pudo consultar la tasa USD en Divisa.do (HTTP '.$usdResponse->status().').');
        }

        $usdRate = $this->pickBestRate($usdResponse->json('data', []));
        if ($usdRate === null) {
            throw new RuntimeException('Divisa.do no devolvió una tasa USD válida.');
        }

        $eurResponse = Http::withHeaders($headers)
            ->timeout(8)
            ->get($baseUrl.'/v1/rates', [
                'currency' => 'EUR',
                'freshness' => 'current',
                'kind' => 'reference',
                'limit' => 5,
            ]);

        $eurRate = $eurResponse->successful()
            ? $this->pickBestRate($eurResponse->json('data', []))
            : null;

        $usdToDop = $usdRate['rate'];
        $eurToDop = $eurRate['rate'] ?? null;

        // EUR per 1 USD = usdToDop / eurToDop (keeps compatibility with CurrentUsdDopRateDto)
        $eurPerUsd = ($eurToDop !== null && (float) $eurToDop > 0.0)
            ? $this->divideDecimal($usdToDop, $eurToDop, 6)
            : null;

        $date = $eurRate['effective_date']
            ?? $usdRate['effective_date']
            ?? now('America/Santo_Domingo')->toDateString();

        $usdMap = ['dop' => $usdToDop];
        if ($eurPerUsd !== null) {
            $usdMap['eur'] = $eurPerUsd;
        }

        return [
            'date' => $date,
            'source' => 'Divisa.do',
            'attribution_url' => 'https://divisa.do',
            'usd' => $usdMap,
            'rates' => [
                'USD' => $usdRate,
                'EUR' => $eurRate,
            ],
        ];
    }

    /**
     * @param  array<int, array<string, mixed>>  $items
     * @return array<string, mixed>|null
     */
    private function pickBestRate(array $items): ?array
    {
        if ($items === []) {
            return null;
        }

        // Prefer Banco Central (bcrd) when available, otherwise first item with sell/buy.
        usort($items, static function (array $a, array $b): int {
            $aScore = (($a['entityId'] ?? '') === 'bcrd' ? 0 : 10) + (isset($a['sell']) && $a['sell'] !== null ? 0 : 1);
            $bScore = (($b['entityId'] ?? '') === 'bcrd' ? 0 : 10) + (isset($b['sell']) && $b['sell'] !== null ? 0 : 1);

            return $aScore <=> $bScore;
        });

        foreach ($items as $item) {
            $sell = $this->normalizeDecimal($item['sell'] ?? null);
            $buy = $this->normalizeDecimal($item['buy'] ?? null);
            $rate = $sell ?? $buy;

            if ($rate === null) {
                continue;
            }

            return [
                'buy' => $buy,
                'sell' => $sell,
                'rate' => $rate,
                'entity' => $item['entityName'] ?? $item['entityId'] ?? null,
                'effective_date' => $item['effectiveDate'] ?? null,
            ];
        }

        return null;
    }

    private function normalizeDecimal(mixed $value): ?string
    {
        if ($value === null) {
            return null;
        }

        $str = trim((string) $value);
        if ($str === '' || ! is_numeric($str) || (float) $str <= 0.0) {
            return null;
        }

        return $str;
    }

    private function divideDecimal(string $numerator, string $denominator, int $scale): string
    {
        if (function_exists('bcdiv')) {
            return bcdiv($numerator, $denominator, $scale);
        }

        return number_format(((float) $numerator) / ((float) $denominator), $scale, '.', '');
    }
}
