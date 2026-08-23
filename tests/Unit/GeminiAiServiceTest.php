<?php

namespace Tests\Unit;

use App\Services\GeminiAiService;
use Illuminate\Support\Facades\Http;
use Tests\TestCase;

class GeminiAiServiceTest extends TestCase
{
    public function test_it_scans_receipt_successfully(): void
    {
        Http::fake([
            'generativelanguage.googleapis.com/*' => Http::response([
                'candidates' => [
                    [
                        'content' => [
                            'parts' => [
                                [
                                    'text' => json_encode([
                                        'is_valid_receipt' => true,
                                        'merchant' => 'Supermercado Nacional',
                                        'amount' => 1250.50,
                                        'currency' => 'DOP',
                                        'date' => '2026-08-23',
                                        'type' => 'EXPENSE',
                                        'suggested_category' => 'cat_supermercado',
                                        'card_last_four' => '4116',
                                        'tax_amount' => 190.50,
                                        'note' => 'Compra víveres',
                                        'confidence' => 0.98,
                                    ]),
                                ],
                            ],
                        ],
                    ],
                ],
            ], 200),
        ]);

        $service = new GeminiAiService('fake-key');
        $result = $service->scanReceipt('fake-image-bytes', 'image/jpeg');

        $this->assertNotNull($result);
        $this->assertTrue($result['is_valid_receipt']);
        $this->assertEquals('Supermercado Nacional', $result['merchant']);
        $this->assertEquals(1250.50, $result['amount']);
        $this->assertEquals('4116', $result['card_last_four']);
    }

    public function test_it_classifies_ambiguous_email(): void
    {
        Http::fake([
            'generativelanguage.googleapis.com/*' => Http::response([
                'candidates' => [
                    [
                        'content' => [
                            'parts' => [
                                [
                                    'text' => json_encode([
                                        'is_financial_transaction' => true,
                                        'event_type' => 'CARD_PURCHASE_APPROVED',
                                        'direction' => 'expense',
                                        'merchant' => 'Uber Eats',
                                        'amount' => 850.00,
                                        'currency' => 'DOP',
                                        'card_last_four' => '8324',
                                        'suggested_category' => 'cat_alimentacion',
                                        'confidence' => 95,
                                    ]),
                                ],
                            ],
                        ],
                    ],
                ],
            ], 200),
        ]);

        $service = new GeminiAiService('fake-key');
        $result = $service->classifyEmail('Aviso de consumo', 'Consumo aprobado en UBER EATS por RD$ 850.00');

        $this->assertNotNull($result);
        $this->assertTrue($result['is_financial_transaction']);
        $this->assertEquals('Uber Eats', $result['merchant']);
        $this->assertEquals(850.00, $result['amount']);
        $this->assertEquals('cat_alimentacion', $result['suggested_category']);
    }

    public function test_it_handles_chat_with_financial_context(): void
    {
        Http::fake([
            'generativelanguage.googleapis.com/*' => Http::response([
                'candidates' => [
                    [
                        'content' => [
                            'parts' => [
                                [
                                    'text' => json_encode([
                                        'reply_markdown' => "Has gastado RD$ 15,200.00 en agosto.\n\n| Categoría | Monto |\n| --- | --- |\n| Alimentación | RD$ 8,500 |",
                                        'action_drafts' => [
                                            [
                                                'merchant' => 'Helados Bon',
                                                'amount' => 160.00,
                                                'currency' => 'DOP',
                                                'type' => 'EXPENSE',
                                                'suggested_category' => 'cat_alimentacion',
                                                'suggested_account' => 'Qik',
                                                'date' => '2026-08-23',
                                                'note' => 'Gusto',
                                            ],
                                        ],
                                    ]),
                                ],
                            ],
                        ],
                    ],
                ],
            ], 200),
        ]);

        $service = new GeminiAiService('fake-key');
        $result = $service->chat(
            [['role' => 'user', 'content' => '¿Cuánto he gastado y anota 160 de helados Bon?']],
            ['accounts' => [['name' => 'Qik', 'balance' => 1000]]]
        );

        $this->assertNotNull($result);
        $this->assertStringContainsString('Has gastado', $result['reply_markdown']);
        $this->assertCount(1, $result['action_drafts']);
        $this->assertEquals('Helados Bon', $result['action_drafts'][0]['merchant']);
        $this->assertEquals(160.00, $result['action_drafts'][0]['amount']);
    }
}
