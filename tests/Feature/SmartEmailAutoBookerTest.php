<?php

namespace Tests\Feature;

use App\Models\Account;
use App\Models\EmailCandidate;
use App\Models\EmailCategorizationRule;
use App\Models\EmailConnection;
use App\Models\ProviderMessage;
use App\Models\User;
use App\Services\DivisaRateService;
use App\Services\FinancialEmailExtractor;
use App\Services\GeminiAiService;
use App\Services\SmartEmailAutoBooker;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Str;
use Tests\TestCase;

class SmartEmailAutoBookerTest extends TestCase
{
    use RefreshDatabase;

    public function test_extractor_picks_contabo_instead_of_paypal_on_paypal_receipt(): void
    {
        $extractor = new FinancialEmailExtractor(new GeminiAiService(''));
        $result = $extractor->extract(
            'Recibo de su pago a CONTABO GmbH',
            'PayPal le informa que ha pagado €46.95 EUR a CONTABO GmbH',
            now()
        );

        $this->assertNotNull($result);
        $this->assertSame('Contabo', $result['merchant']);
        $this->assertSame(4695, $result['amount']);
        $this->assertSame('EUR', $result['currency']);
    }

    public function test_auto_books_paypal_contabo_eur_into_paypal_usd_with_vps_category(): void
    {
        $user = User::factory()->create();
        $now = now()->format('Y-m-d H:i:s');

        DB::table('categories')->insert([
            'id' => 'cat_servicio_vps',
            'user_id' => $user->id,
            'name' => 'Servicio de VPS',
            'icon' => 'receipt_long',
            'color_hex' => '#1565C0',
            'type' => 'EXPENSE',
            'is_deleted' => 0,
            'created_at' => $now,
            'updated_at' => $now,
        ]);

        $paypalAccount = Account::create([
            'id' => (string) Str::uuid(),
            'user_id' => $user->id,
            'name' => 'PayPal',
            'type' => 'BANK',
            'currency' => 'USD',
            'balance' => 30000,
            'is_active' => true,
        ]);

        $conn = EmailConnection::create([
            'user_id' => $user->id,
            'provider' => 'microsoft',
            'status' => 'connected',
            'email' => 'test@outlook.com',
            'access_token' => 'tok',
            'connected_at' => now(),
        ]);

        $msg = ProviderMessage::create([
            'user_id' => $user->id,
            'email_connection_id' => $conn->id,
            'provider' => 'microsoft',
            'provider_message_id' => 'msg-contabo-1',
            'subject' => 'Recibo de su pago a CONTABO GmbH',
            'snippet' => 'Ha pagado €46.95 EUR a CONTABO GmbH',
            'sender_domain' => 'paypal.com',
            'occurred_at' => now(),
        ]);

        $candidate = EmailCandidate::create([
            'user_id' => $user->id,
            'provider_message_id' => $msg->id,
            'provider' => 'microsoft',
            'merchant' => 'Contabo',
            'amount' => 4695,
            'currency' => 'EUR',
            'direction' => 'expense',
            'event_type' => 'RECEIPT_CONFIRMED',
            'status' => 'pending',
            'confidence' => 90,
            'occurred_at' => now(),
            'subject' => 'Recibo de su pago a CONTABO GmbH',
        ]);

        Cache::put('divisa.exchange_rates.v1', [
            'date' => '2026-12-16',
            'source' => 'Divisa.do',
            'attribution_url' => 'https://divisa.do',
            'usd' => ['dop' => '62.2227', 'eur' => '0.933969'],
            'rates' => [
                'USD' => ['rate' => '62.2227'],
                'EUR' => ['rate' => '66.6218'],
            ],
        ], 3600);

        $booker = new SmartEmailAutoBooker(new GeminiAiService(''), new DivisaRateService());
        $booked = $booker->autoBookForUser($user);

        $this->assertSame(1, $booked);
        $candidate->refresh();
        $paypalAccount->refresh();

        $this->assertSame('categorized', $candidate->status);
        // 46.95 / 0.933969 = 50.27 USD -> 300.00 - 50.27 = 249.73 USD (24973 minor)
        $this->assertSame(24973, $paypalAccount->balance);
        $this->assertDatabaseHas('transactions', [
            'user_id' => $user->id,
            'account_id' => $paypalAccount->id,
            'category_id' => 'cat_servicio_vps',
            'amount' => -5027,
        ]);
    }

    public function test_uses_gemini_for_unknown_merchant_and_learns_rule(): void
    {
        $user = User::factory()->create();
        $now = now()->format('Y-m-d H:i:s');

        DB::table('categories')->insert([
            [
                'id' => 'cat_otros',
                'user_id' => $user->id,
                'name' => 'Otros',
                'icon' => 'card_giftcard',
                'color_hex' => '#90A4AE',
                'type' => 'BOTH',
                'is_deleted' => 0,
                'created_at' => $now,
                'updated_at' => $now,
            ],
            [
                'id' => 'cat_ia_custom',
                'user_id' => $user->id,
                'name' => 'IA',
                'icon' => 'bolt',
                'color_hex' => '#7E57C2',
                'type' => 'EXPENSE',
                'is_deleted' => 0,
                'created_at' => $now,
                'updated_at' => $now,
            ],
        ]);

        $qikCard = Account::create([
            'id' => (string) Str::uuid(),
            'user_id' => $user->id,
            'name' => 'Qik Tarjeta de Crédito',
            'type' => 'CREDIT_CARD',
            'currency' => 'DOP',
            'card_last_four' => '8324',
            'balance' => 0,
            'is_active' => true,
        ]);

        $conn = EmailConnection::create([
            'user_id' => $user->id,
            'provider' => 'microsoft',
            'status' => 'connected',
            'email' => 'test@outlook.com',
            'access_token' => 'tok',
            'connected_at' => now(),
        ]);

        $msg = ProviderMessage::create([
            'user_id' => $user->id,
            'email_connection_id' => $conn->id,
            'provider' => 'microsoft',
            'provider_message_id' => 'msg-cursor-1',
            'subject' => 'Usaste tu tarjeta de crédito Qik',
            'snippet' => 'Consumo en PERPLEXITY PRO LABS por RD$ 1,240.00 tarjeta ****8324',
            'sender_domain' => 'qik.do',
            'occurred_at' => now(),
        ]);

        EmailCandidate::create([
            'user_id' => $user->id,
            'provider_message_id' => $msg->id,
            'provider' => 'microsoft',
            'merchant' => 'PERPLEXITY PRO LABS',
            'card_last_four' => '8324',
            'amount' => 124000,
            'currency' => 'DOP',
            'direction' => 'expense',
            'event_type' => 'CARD_PURCHASE_APPROVED',
            'status' => 'pending',
            'confidence' => 90,
            'occurred_at' => now(),
            'subject' => 'Usaste tu tarjeta de crédito Qik',
        ]);

        Http::fake([
            'https://generativelanguage.googleapis.com/*' => Http::response([
                'candidates' => [[
                    'content' => [
                        'parts' => [[
                            'text' => json_encode([
                                'is_financial_transaction' => true,
                                'event_type' => 'CARD_PURCHASE_APPROVED',
                                'direction' => 'expense',
                                'merchant' => 'PERPLEXITY PRO LABS',
                                'amount' => 1240.00,
                                'currency' => 'DOP',
                                'card_last_four' => '8324',
                                'suggested_category' => 'cat_ia_custom',
                                'confidence' => 94,
                            ]),
                        ]],
                    ],
                ]],
            ], 200),
        ]);

        $booker = new SmartEmailAutoBooker(new GeminiAiService('fake-key', 'gemini-2.5-flash'), new DivisaRateService());
        $booked = $booker->autoBookForUser($user);

        $this->assertSame(1, $booked);
        $this->assertDatabaseHas('transactions', [
            'user_id' => $user->id,
            'account_id' => $qikCard->id,
            'category_id' => 'cat_ia_custom',
            'amount' => -124000,
        ]);
        $this->assertTrue(
            EmailCategorizationRule::query()
                ->where('user_id', $user->id)
                ->where('merchant', 'PERPLEXITY PRO LABS')
                ->where('category', 'cat_ia_custom')
                ->exists()
        );
    }
}
