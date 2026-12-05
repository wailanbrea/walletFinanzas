<?php

namespace Tests\Unit;

use App\Models\Account;
use App\Models\Transaction;
use App\Models\User;
use App\Services\PayPalSyncService;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\Client\Request as HttpRequest;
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
            'opening_balance' => 1000, // US$ 10.00 iniciales (debe conservarse intacto)
            'is_active' => true,
        ]);

        $this->seedCategories($this->user->id);
    }

    private function seedCategories(int $userId): void
    {
        foreach ([
            ['id' => 'cat_salario', 'name' => 'Salario', 'type' => 'INCOME'],
            ['id' => 'cat_servicios', 'name' => 'Servicios', 'type' => 'EXPENSE'],
            ['id' => 'cat_entretenimiento', 'name' => 'Entretenimiento', 'type' => 'EXPENSE'],
            ['id' => 'cat_compras', 'name' => 'Compras', 'type' => 'EXPENSE'],
            ['id' => 'cat_transferencias', 'name' => 'Transferencias', 'type' => 'BOTH'],
            ['id' => 'cat_otros', 'name' => 'Otros', 'type' => 'BOTH'],
        ] as $cat) {
            DB::table('categories')->insert([
                'id' => $cat['id'],
                'user_id' => $userId,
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

    public function test_syncs_transactions_deposits_and_reconciles_held_balance_without_mutating_opening_balance(): void
    {
        Http::fake([
            'https://api-m.paypal.com/v1/oauth2/token' => Http::response([
                'access_token' => 'fake-token',
                'scope' => 'https://uri.paypal.com/services/reporting/search/read https://uri.paypal.com/services/reporting/balances/read',
            ], 200),
            'https://api-m.paypal.com/v1/reporting/transactions*' => function (HttpRequest $request) {
                $this->assertSame('Y', $request['balance_affecting_records_only']);

                return Http::response([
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
                                'transaction_id' => 'TX-T0300-DEPOSIT',
                                'transaction_event_code' => 'T0300',
                                'transaction_status' => 'S',
                                'transaction_initiation_date' => '2026-12-05T16:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '50.00'],
                                'transaction_subject' => 'Depósito bancario a PayPal',
                            ],
                        ],
                        [
                            'transaction_info' => [
                                'transaction_id' => 'TX-PARTIAL-REFUND',
                                'transaction_status' => 'S',
                                'transaction_initiation_date' => '2026-12-05T17:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '-25.00'],
                                'transaction_subject' => 'Reembolso parcial cliente',
                            ],
                        ],
                    ],
                ], 200);
            },
            'https://api-m.paypal.com/v1/reporting/balances*' => Http::response([
                'as_of_time' => '2026-12-05T18:00:00Z',
                'balances' => [
                    [
                        'currency' => 'USD',
                        // 100.00 retenidos (available = 313.10, total = 413.10)
                        'available_balance' => ['currency_code' => 'USD', 'value' => '313.10'],
                        'total_balance' => ['currency_code' => 'USD', 'value' => '413.10'],
                    ],
                ],
            ], 200),
        ]);

        $service = new PayPalSyncService();
        $result = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);

        $this->assertSame(3, $result['imported']);
        $this->assertTrue($result['reconciled']);
        $this->assertSame(31310, $result['provider_available_balance']);
        $this->assertSame(41310, $result['provider_total_balance']);

        $fresh = $this->paypalAccount->fresh();
        // opening_balance (1000) nunca debe ser modificado silenciosamente
        $this->assertSame(1000, $fresh->opening_balance);
        // Suma completada = 37810 + 5000 - 2500 = 40310; calculated = 1000 + 40310 = 41310 => diff = 0
        $this->assertSame(0, $fresh->balance_difference);
        $this->assertSame(31310, $fresh->provider_available_balance);
        $this->assertSame(41310, $fresh->provider_total_balance);
        $this->assertNotNull($fresh->balance_updated_at);

        // Depósito bancario real T0300 registrado como transferencia
        $this->assertDatabaseHas('transactions', [
            'account_id' => $this->paypalAccount->id,
            'amount' => 5000,
            'category_id' => 'cat_transferencias',
        ]);
    }

    public function test_allows_distinct_purchases_with_same_amount_and_links_matching_email_transaction(): void
    {
        // Transacción previa importada por correo: Contabo -55.00
        $emailTx = Transaction::create([
            'id' => '22222222-2222-4222-8222-222222222222',
            'user_id' => $this->user->id,
            'idempotency_key' => '33333333-3333-4333-8333-333333333333',
            'account_id' => $this->paypalAccount->id,
            'amount' => -5500,
            'currency' => 'USD',
            'description' => 'Contabo VPS desde correo',
            'category_id' => 'cat_servicios',
            'occurred_at' => '2026-12-05 15:00:00',
            'status' => 'completed',
        ]);
        $this->paypalAccount->update(['balance' => -5500]);

        Http::fake([
            'https://api-m.paypal.com/v1/oauth2/token' => Http::response([
                'access_token' => 'fake-token',
                'scope' => 'https://uri.paypal.com/services/reporting/search/read',
            ], 200),
            'https://api-m.paypal.com/v1/reporting/transactions*' => Http::response([
                'total_pages' => 1,
                'transaction_details' => [
                    // Mismo comercio y monto que el correo => debe vincularse, no duplicarse
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-CONTABO-REAL',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-05T15:10:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '-55.00'],
                            'transaction_subject' => 'Contabo GmbH Server',
                        ],
                    ],
                    // Compra 1 por 10.99 (Spotify)
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-SPOTIFY-1099',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-04T12:00:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '-10.99'],
                            'transaction_subject' => 'Spotify Family',
                        ],
                    ],
                    // Compra 2 por el mismo monto 10.99 en otro comercio (Apple) => NO debe omitirse
                    [
                        'transaction_info' => [
                            'transaction_id' => 'TX-APPLE-1099',
                            'transaction_status' => 'S',
                            'transaction_initiation_date' => '2026-12-05T12:00:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '-10.99'],
                            'transaction_subject' => 'Apple Services',
                        ],
                    ],
                ],
            ], 200),
        ]);

        $service = new PayPalSyncService();
        $result = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);

        $this->assertSame(2, $result['imported']); // Spotify + Apple
        $this->assertSame(1, $result['linked']);   // Contabo vinculado al ID de PayPal
        $this->assertFalse($result['reconciled']); // Sin scope balances/read degrada limpio
        $this->assertSame(-7698, $this->paypalAccount->fresh()->balance); // -55.00 - 10.99 - 10.99

        // El movimiento de correo ahora quedó vinculado a un nuevo idempotency_key determinista de PayPal
        $this->assertNotSame('33333333-3333-4333-8333-333333333333', $emailTx->fresh()->idempotency_key);
    }

    public function test_handles_pending_to_completed_to_reversed_and_multiple_pages(): void
    {
        Http::fake([
            'https://api-m.paypal.com/v1/oauth2/token' => Http::response([
                'access_token' => 'fake-token',
                'scope' => 'https://uri.paypal.com/services/reporting/search/read https://uri.paypal.com/services/reporting/balances/read',
            ], 200),
            'https://api-m.paypal.com/v1/reporting/transactions*' => function (HttpRequest $request) {
                static $call = 0;
                $call++;
                $page = (int) ($request['page'] ?? 1);

                // Sync 1 (2 páginas): página 1 = Pending, página 2 = Completed
                if ($call === 1 && $page === 1) {
                    return Http::response([
                        'total_pages' => 2,
                        'transaction_details' => [[
                            'transaction_info' => [
                                'transaction_id' => 'TX-FLOW-01',
                                'transaction_status' => 'P',
                                'transaction_initiation_date' => '2026-12-05T10:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '100.00'],
                            ],
                        ]],
                    ], 200);
                }
                if ($call === 2 && $page === 2) {
                    return Http::response([
                        'total_pages' => 2,
                        'transaction_details' => [[
                            'transaction_info' => [
                                'transaction_id' => 'TX-FLOW-02',
                                'transaction_status' => 'S',
                                'transaction_initiation_date' => '2026-12-05T11:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '50.00'],
                            ],
                        ]],
                    ], 200);
                }
                // Sync 2: TX-FLOW-01 pasa a Completed (S)
                if ($call === 3) {
                    return Http::response([
                        'total_pages' => 1,
                        'transaction_details' => [[
                            'transaction_info' => [
                                'transaction_id' => 'TX-FLOW-01',
                                'transaction_status' => 'S',
                                'transaction_initiation_date' => '2026-12-05T10:00:00Z',
                                'transaction_amount' => ['currency_code' => 'USD', 'value' => '100.00'],
                            ],
                        ]],
                    ], 200);
                }
                // Sync 3: TX-FLOW-01 se revierte (V)
                return Http::response([
                    'total_pages' => 1,
                    'transaction_details' => [[
                        'transaction_info' => [
                            'transaction_id' => 'TX-FLOW-01',
                            'transaction_status' => 'V',
                            'transaction_initiation_date' => '2026-12-05T10:00:00Z',
                            'transaction_amount' => ['currency_code' => 'USD', 'value' => '100.00'],
                        ],
                    ]],
                ], 200);
            },
            'https://api-m.paypal.com/v1/reporting/balances*' => Http::response(['name' => 'NOT_FOUND'], 404),
        ]);

        $service = new PayPalSyncService();

        $r1 = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);
        $this->assertSame(2, $r1['imported']);
        $this->assertSame(5000, $this->paypalAccount->fresh()->balance); // Solo TX-FLOW-02 completed

        $r2 = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);
        $this->assertSame(1, $r2['updated']);
        $this->assertSame(15000, $this->paypalAccount->fresh()->balance); // +100.00 de TX-FLOW-01

        $r3 = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);
        $this->assertSame(1, $r3['updated']);
        $this->assertSame(5000, $this->paypalAccount->fresh()->balance); // Revertido -100.00
    }

    public function test_skips_when_concurrent_sync_lock_is_held(): void
    {
        $lock = Cache::lock("paypal_sync_lock:{$this->paypalAccount->id}", 60);
        $this->assertTrue($lock->get());

        try {
            $service = new PayPalSyncService();
            $result = $service->syncAccount($this->paypalAccount, 'cid', 'secret', 7);

            $this->assertTrue($result['concurrent_skipped']);
            $this->assertSame(0, $result['imported']);
        } finally {
            $lock->release();
        }
    }

    public function test_isolates_same_paypal_transaction_id_across_distinct_accounts(): void
    {
        $otherUser = User::factory()->create();
        $otherAccount = Account::create([
            'id' => '99999999-9999-4999-8999-999999999999',
            'user_id' => $otherUser->id,
            'name' => 'PayPal Otro Usuario',
            'type' => 'BANK',
            'balance' => 0,
            'currency' => 'USD',
            'institution_name' => 'PayPal Business',
            'country_code' => 'US',
            'opening_balance' => 0,
            'is_active' => true,
        ]);
        $this->seedCategories($otherUser->id);

        Http::fake([
            'https://api-m.paypal.com/v1/oauth2/token' => Http::response(['access_token' => 't'], 200),
            'https://api-m.paypal.com/v1/reporting/transactions*' => Http::response([
                'total_pages' => 1,
                'transaction_details' => [[
                    'transaction_info' => [
                        'transaction_id' => 'SHARED-TX-123',
                        'transaction_status' => 'S',
                        'transaction_initiation_date' => '2026-12-05T12:00:00Z',
                        'transaction_amount' => ['currency_code' => 'USD', 'value' => '25.00'],
                    ],
                ]],
            ], 200),
        ]);

        $service = new PayPalSyncService();
        $r1 = $service->syncAccount($this->paypalAccount, 'cid1', 'sec1', 7);
        $r2 = $service->syncAccount($otherAccount, 'cid2', 'sec2', 7);

        $this->assertSame(1, $r1['imported']);
        $this->assertSame(1, $r2['imported']);
        $this->assertSame(2500, $this->paypalAccount->fresh()->balance);
        $this->assertSame(2500, $otherAccount->fresh()->balance);
    }
}
