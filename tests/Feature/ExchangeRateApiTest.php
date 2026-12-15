<?php

namespace Tests\Feature;

use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Tests\TestCase;

class ExchangeRateApiTest extends TestCase
{
    public function test_returns_usd_and_eur_rates_from_divisa_and_caches_result(): void
    {
        Cache::forget('divisa.exchange_rates.v1');
        config([
            'services.divisa.api_key' => 'dv_live_test_key',
            'services.divisa.base_url' => 'https://api.divisa.do',
            'services.divisa.cache_ttl_seconds' => 3600,
        ]);

        Http::fake([
            'https://api.divisa.do/v1/rates*currency=USD*' => Http::response([
                'data' => [
                    [
                        'currency' => 'USD',
                        'buy' => '61.9507',
                        'sell' => '62.2227',
                        'entityId' => 'bcrd',
                        'entityName' => 'Banco Central',
                        'effectiveDate' => '2026-12-14',
                    ],
                ],
            ], 200),
            'https://api.divisa.do/v1/rates*currency=EUR*' => Http::response([
                'data' => [
                    [
                        'currency' => 'EUR',
                        'buy' => '66.6218',
                        'sell' => null,
                        'entityId' => 'dgii',
                        'entityName' => 'DGII',
                        'effectiveDate' => '2026-12-15',
                    ],
                ],
            ], 200),
        ]);

        $response = $this->getJson('/api/v1/exchange-rates');

        $response->assertOk()
            ->assertJsonPath('date', '2026-12-15')
            ->assertJsonPath('source', 'Divisa.do')
            ->assertJsonPath('attribution_url', 'https://divisa.do')
            ->assertJsonPath('usd.dop', '62.2227')
            ->assertJsonPath('rates.USD.sell', '62.2227')
            ->assertJsonPath('rates.EUR.buy', '66.6218');

        $this->assertNotNull($response->json('usd.eur'));

        // Second request must be served from cache without calling Divisa.do again
        $this->getJson('/api/v1/exchange-rates')->assertOk();
        Http::assertSentCount(2);
    }

    public function test_returns_503_when_divisa_is_unavailable(): void
    {
        Cache::forget('divisa.exchange_rates.v1');
        config([
            'services.divisa.api_key' => 'dv_live_test_key',
            'services.divisa.base_url' => 'https://api.divisa.do',
        ]);

        Http::fake([
            'https://api.divisa.do/*' => Http::response(['error' => 'upstream down'], 502),
        ]);

        $this->getJson('/api/v1/exchange-rates')->assertStatus(503);
    }
}
