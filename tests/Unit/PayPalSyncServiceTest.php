<?php

namespace Tests\Unit;

use App\Models\Account;
use App\Models\Transaction;
use App\Models\User;
use App\Services\PayPalSyncService;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Tests\TestCase;

class PayPalSyncServiceTest extends TestCase
{
    use RefreshDatabase;

    private User $user;
    private Account $paypalAccount;

    protected function setUp(): void
    {
        parent::setUp();

        Cache::flush();

        $this->user = User::factory()->create();
        $this->paypalAccount = Account::create([
            'id' => '11111111-1111-4111-8111-111111111111',
            'user_id' => $this->user->id,
            'name' => 'PayPal BSolutions',
            'type' => 'BANK',
            'balance' => 0,
            'currency' => 'USD',
            'institution_name' => 'PayPal Business',
            'country_code' => 'US',
            'opening_balance' => 0,
            'is_active' => true,
        ]);

        foreach ([
            ['id' => 'cat_salario', 'name' => 'Salario', 'type' => 'INCOME'],
            ['id' => 'cat_servicios', 'name' => 'Servicios', 'type' => 'EXPENSE'],
            ['id' => 'cat_entretenimiento', 'name' => 'Entretenimiento', 'type' => 'EXPENSE'],
            ['id' => 'cat_otros', 'name' => 'Otros', 'type' => 'BOTH'],
        ] as $cat) {
            DB::table('categories')->insert([
                'id' => $cat['id'],
                'user_id' => $this->user->id,
                'name' => $cat['name'],
                'icon' => 'payments',
                'color_hex' => '#1565C0',
                'type' => $cat['type'],
                'is_deleted' => false,
                'created_at' => now(),
                'updated_at' => now(),
            ]);
        }
    }

    public function test_parses_signed_minor_units_without_float_precision_loss(): void
    {
        $service = new PayPalSyncService();

        $this->assertSame(1999, $service->parseSignedMinorUnits('19.99'));
        $this->assertSame(-4685, $service->parseSignedMinorUnits('-46.85'));
        $this->assertSame(123456, $service->parseSignedMinorUnits('1,234.56'));
        $this->assertSame(40000, $service->parseSignedMinorUnits('+400'));
        $this->assertSame(33386, $service->parseSignedMinorUnits('333.86'));
    }

    public function test_syncs_transactions_categorizes_and_reconciles_real_balance(): void
    {
        Http::fake([
            'https://api-m.paypal.com/v1/oauth2/token' => Http::response(['access_token' => 'fake-token'], 200),
            'https://api-m.paypal.com/v1/reporting/transactions*' => Http::response([
                'total_pages' => 1,
                'transaction_details' => [
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-KEYLA-01',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-05T15:00:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '400.00'],
                            'fee_amount' => ['currency_code' => 'USD', 'value' => '-21.90'],
                            'transaction_subject' => 'Pago sistema KeylaShop',
                        ],
                        'payer_info' => [
                            'payer_name' => ['alternate_full_name' => 'Cliente KeylaShop'],
                        ],
                    ],
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-CONTABO-02',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-05T16:00:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '-55.00'],
                            'transaction_subject' => 'Contabo VPS Linux',
                        ],
                    ],
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-EPIC-03',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-05T17:00:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '-11.99'],
                            'transaction_subject' => 'Epic Games Subscription',
                        ],
                    ],
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-CARD-FUND-04',
                            'transaction_event_code' => 'T0300',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-05T17:05:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '11.99'],
                        ],
                    ],
                ],
            ], 200),
            'https://api-m.paypal.com/v1/reporting/balances*' => Http::response([
                'balances' => [
                    [
                        'currency' => 'USD',
                        'available_balance' => ['currency_code' => 'USD', 'value' => '333.86'],
                    ],
                ],
            ], 200),
        ]);

        $service = new PayPalSyncService();
        $result = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);

        $this->assertSame(3, $result['imported']);
        $this->assertTrue($result['reconciled']);
        $this->assertSame(33386, $result['real_balance_minor']);

        $freshAccount = $this->paypalAccount->fresh();
        $this->assertSame(33386, $freshAccount->balance);

        $this->assertDatabaseHas('transactions', [
            'account_id' => $this->paypalAccount->id,
            'amount' => 37810, // 400.00 - 21.90 fee
            'category_id' => 'cat_salario',
            'status' => 'completed',
        ]);
        $this->assertDatabaseHas('transactions', [
            'account_id' => $this->paypalAccount->id,
            'amount' => -5500,
            'category_id' => 'cat_servicios',
        ]);
        $this->assertDatabaseHas('transactions', [
            'account_id' => $this->paypalAccount->id,
            'amount' => -1199,
            'category_id' => 'cat_entretenimiento',
        ]);
    }

    public function test_updates_transaction_status_and_prevents_email_duplicates(): void
    {
        // Simula movimiento previo importado por correo en la misma ventana y monto
        Transaction::create([
            'id' => '22222222-2222-4222-8222-222222222222',
            'user_id' => $this->user->id,
            'idempotency_key' => '33333333-3333-4333-8333-333333333333',
            'account_id' => $this->paypalAccount->id,
            'amount' => -5500,
            'currency' => 'USD',
            'description' => 'Contabo desde correo',
            'category_id' => 'cat_servicios',
            'occurred_at' => '2026-12-05 16:00:00',
            'status' => 'completed',
        ]);
        $this->paypalAccount->update(['balance' => -5500]);

        // Primera pasada: TX-PEND viene en estado Pending (P) y Contabo ya existe
        Http::fake([
            'https://api-m.paypal.com/v1/oauth2/token' => Http::response(['access_token' => 'fake-token'], 200),
            'https://api-m.paypal.com/v1/reporting/transactions*' => Http::sequence()
                ->push([
                    'total_pages' => 1,
                    'transaction_details' => [
                        [
                            'transaction_info' => [
                                'transaction_id' => 'TX-CONTABO-DUP',
                                'transaction_status' => 'S',
                                'transaction_initiation_date' => '2026-12-05T16:10:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '-55.00'],
                            ],
                        ],
                        [
                            'transaction_info' => [
                                'transaction_id' => 'TX-PEND-01',
                                'transaction_status' => 'P',
                                'transaction_initiation_date' => '2026-12-05T18:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '100.00'],
                            ],
                        ],
                    ],
                ], 200)
                ->push([
                    'total_pages' => 1,
                    'transaction_details' => [
                        [
                            'transaction_info' => [
                                'transaction_id' => 'TX-PEND-01',
                                'transaction_status' => 'S',
                                'transaction_initiation_date' => '2026-12-05T18:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '100.00'],
                            ],
                        ],
                    ],
                ], 200),
            'https://api-m.paypal.com/v1/reporting/balances*' => Http::response(['name' => 'NOT_FOUND'], 404),
        ]);

        $service = new PayPalSyncService();
        $first = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);

        $this->assertSame(1, $first['imported']); // Solo TX-PEND-01 (Contabo omitido por deduplicación)
        $this->assertSame(1, $first['skipped']);
        $this->assertSame(-5500, $this->paypalAccount->fresh()->balance); // Pending aún no afecta balance

        // Segunda pasada: TX-PEND-01 cambia de Pending -> Completed
        $second = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);
        $this->assertSame(1, $second['updated']);
        $this->assertSame(4500, $this->paypalAccount->fresh()->balance); // -55.00 + 100.00 = +45.00
    }
}
