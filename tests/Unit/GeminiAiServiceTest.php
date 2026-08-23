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
}
