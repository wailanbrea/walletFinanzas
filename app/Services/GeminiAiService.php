<?php

namespace App\Services;

use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Log;

class GeminiAiService
{
    private string $apiKey;
    private string $model;
    private array $fallbackModels = [
        'gemini-2.5-flash',
        'gemini-2.5-flash-lite',
        'gemini-flash-latest',
    ];

    public function __construct(?string $apiKey = null, ?string $model = null)
    {
        $this->apiKey = $apiKey ?? (string) config('services.gemini.api_key', '');
        $this->model = $model ?? (string) config('services.gemini.model', 'gemini-2.5-flash');
    }

    public function isConfigured(): bool
    {
        return !empty($this->apiKey);
    }

    /**
     * Ejecuta la llamada a Gemini intentando el modelo principal y haciendo fallback si hay alta demanda o fallo (503/429/404).
     */
    private function callGemini(array $contents, int $timeout = 15): ?string
    {
        if (!$this->isConfigured()) {
            return null;
        }

        $modelsToTry = array_values(array_unique(array_merge([$this->model], $this->fallbackModels)));

        foreach ($modelsToTry as $m) {
            try {
                $url = "https://generativelanguage.googleapis.com/v1beta/models/{$m}:generateContent?key={$this->apiKey}";
                $response = Http::timeout($timeout)
                    ->withHeaders(['Content-Type' => 'application/json'])
                    ->post($url, [
                        'contents' => $contents,
                        'generationConfig' => [
                            'responseMimeType' => 'application/json',
                            'temperature' => 0.1,
                        ],
                    ]);

                if ($response->successful()) {
                    $text = $response->json('candidates.0.content.parts.0.text');
                    if (!empty($text)) {
                        return $text;
                    }
                }

                Log::warning("GeminiAiService call to model {$m} returned status {$response->status()}: {$response->body()}");
            } catch (\Throwable $e) {
                Log::warning("GeminiAiService exception on model {$m}: " . $e->getMessage());
            }
        }

        return null;
    }

    /**
     * Escanea una imagen de recibo, factura o comprobante bancario con Gemini Vision.
     */
    public function scanReceipt(string $imageBytes, string $mimeType = 'image/jpeg'): ?array
    {
        if (!$this->isConfigured()) {
            Log::warning('GeminiAiService: GEMINI_API_KEY no está configurada.');
            return null;
        }

        $systemPrompt = <<<PROMPT
Eres un asistente experto en contabilidad financiera y procesamiento de facturas, recibos y comprobantes bancarios en República Dominicana e internacional.
Analiza la imagen adjunta y extrae la información financiera exacta.

Debes responder ÚNICAMENTE con un objeto JSON válido con esta estructura:
{
  "is_valid_receipt": true,
  "merchant": "Nombre limpio del comercio o entidad (ej: SM Nacional, Farmacia Carol, Shell, Banreservas, Uber Eats)",
  "amount": 1250.50,
  "currency": "DOP",
  "date": "YYYY-MM-DD",
  "type": "EXPENSE",
  "suggested_category": "cat_supermercado",
  "card_last_four": "1234",
  "tax_amount": 0.0,
  "note": "Breve descripción o detalle de los artículos principales",
  "confidence": 0.95
}

Reglas:
1. "currency" debe ser "DOP", "USD" o "EUR". Por defecto en RD es "DOP".
2. "type" debe ser "EXPENSE" (para compras/gastos), "INCOME" (para depósitos/recibos de cobro) o "TRANSFER" (para transferencias o pagos de tarjeta).
3. "suggested_category" debe ser uno de: "cat_alimentacion", "cat_supermercado", "cat_salud", "cat_transporte", "cat_servicios", "cat_entretenimiento", "cat_educacion", "cat_compras", "cat_viajes", "cat_restaurantes", "cat_otros".
4. "date" debe estar en formato ISO YYYY-MM-DD. Si no tiene año visible, usa el año actual (2026).
5. "card_last_four" son los últimos 4 dígitos si aparecen en el recibo (ej: **** 4116 -> "4116"). Si no hay, pon null.
6. Si la imagen NO es un recibo financiero o es ilegible, pon "is_valid_receipt": false.
PROMPT;

        try {
            $base64Image = base64_encode($imageBytes);
            $contents = [
                [
                    'parts' => [
                        ['text' => $systemPrompt],
                        [
                            'inlineData' => [
                                'mimeType' => $mimeType,
                                'data' => $base64Image,
                            ],
                        ],
                    ],
                ],
            ];

            $jsonText = $this->callGemini($contents, 25);
            if (empty($jsonText)) {
                return null;
            }

            $parsed = json_decode($jsonText, true);
            if (!is_array($parsed) || empty($parsed['is_valid_receipt']) || empty($parsed['amount'])) {
                return null;
            }

            return $parsed;
        } catch (\Throwable $e) {
            Log::error('GeminiAiService scanReceipt exception: ' . $e->getMessage());
            return null;
        }
    }

    /**
     * Clasifica semánticamente un correo o notificación bancaria ambigua.
     *
     * @param  array<string, string>  $userCategories  Mapa [category_id => category_name] del usuario
     */
    public function classifyEmail(string $subject, string $bodyText, array $userCategories = []): ?array
    {
        if (!$this->isConfigured()) {
            return null;
        }

        $categoriesInstruction = !empty($userCategories)
            ? implode(', ', array_map(
                static fn (string $id, string $name): string => "\"{$id}\" ({$name})",
                array_keys($userCategories),
                array_values($userCategories)
            ))
            : '"cat_alimentacion", "cat_supermercado", "cat_salud", "cat_transporte", "cat_servicios", "cat_servicio_vps", "cat_entretenimiento", "cat_educacion", "cat_compras", "cat_otros"';

        $systemPrompt = <<<PROMPT
Eres un extractor financiero bancario de alta precisión para República Dominicana y pagos internacionales (PayPal, tarjetas Qik, Banreservas, Popular, BHD).
Analiza el siguiente asunto y cuerpo de correo bancario o notificación.
Determina si corresponde a un movimiento financiero real y extrae sus datos estructurados.

Responde ÚNICAMENTE con un objeto JSON válido con esta estructura:
{
  "is_financial_transaction": true,
  "event_type": "CARD_PURCHASE_APPROVED | TRANSFER_OUT | TRANSFER_IN | INTERNAL_TRANSFER | CARD_PAYMENT | REFUND_REVERSAL | BANK_FEE_TAX | CASH_WITHDRAWAL | DEPOSIT | RECEIPT_CONFIRMED",
  "direction": "expense | income | transfer",
  "merchant": "Nombre limpio del comercio real o destinatario (en recibos de PayPal usa el comercio pagado, ej. CONTABO GmbH, NO 'PayPal')",
  "amount": 1500.00,
  "currency": "DOP",
  "card_last_four": "8324",
  "suggested_category": "cat_alimentacion",
  "confidence": 95
}

Reglas:
1. Si el correo es una oferta publicitaria, promoción de tarjeta, préstamo preaprobado o aviso no transaccional, pon "is_financial_transaction": false.
2. "direction" debe ser "expense" para compras/gastos/comisiones, "income" para nómina/depósitos/cashback entrantes, o "transfer" para traspasos entre cuentas/pago a tarjeta.
3. En recibos de PayPal: extrae el comercio real pagado (ej. "CONTABO GmbH", "Meta Platforms") en "merchant". Si el recibo muestra un total ya convertido a USD cargado a la cuenta PayPal, usa ese monto y currency "USD".
4. Elige el ID de "suggested_category" EXCLUSIVAMENTE de esta lista real del usuario: {$categoriesInstruction}.
PROMPT;

        try {
            $userContent = "ASUNTO: {$subject}\n\nCUERPO:\n" . substr($bodyText, 0, 4000);
            $contents = [
                [
                    'parts' => [
                        ['text' => $systemPrompt],
                        ['text' => $userContent],
                    ],
                ],
            ];

            $jsonText = $this->callGemini($contents, 15);
            if (empty($jsonText)) {
                return null;
            }

            $parsed = json_decode($jsonText, true);
            if (!is_array($parsed) || empty($parsed['is_financial_transaction']) || empty($parsed['amount'])) {
                return null;
            }

            return $parsed;
        } catch (\Throwable $e) {
            Log::error('GeminiAiService classifyEmail exception: ' . $e->getMessage());
            return null;
        }
    }

    /**
     * Interpreta texto libre o dictado por voz para crear un borrador de transacción.
     */
    public function parseNaturalLanguage(string $text, array $accountNames = [], array $categoryNames = []): ?array
    {
        if (!$this->isConfigured()) {
            return null;
        }

        $accountsList = !empty($accountNames) ? implode(', ', $accountNames) : 'Efectivo/Cartera, Qik, Popular, Banreservas, BHD';
        $categoriesList = !empty($categoryNames) ? implode(', ', $categoryNames) : 'Alimentación, Supermercado, Salud, Transporte, Servicios, Entretenimiento, Educación, Compras';

        $systemPrompt = <<<PROMPT
Eres un asistente que convierte órdenes en lenguaje natural (escritas o dictadas por voz) en transacciones financieras para República Dominicana.
Cuentas del usuario disponibles: [{$accountsList}]
Categorías disponibles: [{$categoriesList}]

Texto del usuario: "{$text}"

Responde ÚNICAMENTE con un JSON válido con esta estructura:
{
  "is_valid": true,
  "merchant": "Nombre del comercio o concepto",
  "amount": 500.00,
  "currency": "DOP",
  "type": "EXPENSE",
  "suggested_category": "cat_alimentacion",
  "suggested_account": "Cartera",
  "date": "YYYY-MM-DD",
  "note": "Texto descriptivo limpio"
}

Reglas:
- Si el usuario dice "ayer", calcula la fecha de ayer.
- "type": Usa "INCOME" si dice "ingreso", "cobré", "me pagaron", "gané", "recibí", "depósito"; usa "EXPENSE" para gastos, pagos o compras; "TRANSFER" para transferencias.
- "suggested_account": Si menciona "cartera", "efectivo" o "bolsillo", asigna "Cartera".
- "currency": Por defecto "DOP" salvo que mencione explícitamente "dólares" o "USD".
PROMPT;

        try {
            $contents = [
                [
                    'parts' => [
                        ['text' => $systemPrompt],
                    ],
                ],
            ];

            $jsonText = $this->callGemini($contents, 12);
            if (empty($jsonText)) {
                return null;
            }

            $parsed = json_decode($jsonText, true);
            if (!is_array($parsed) || empty($parsed['is_valid']) || empty($parsed['amount'])) {
                return null;
            }

            return $parsed;
        } catch (\Throwable $e) {
            Log::error('GeminiAiService parseNaturalLanguage exception: ' . $e->getMessage());
            return null;
        }
    }

    /**
     * Chat conversacional financiero enriquecido con el estado y movimientos del usuario.
     */
    public function chat(array $messages, array $financialContext = []): ?array
    {
        if (!$this->isConfigured()) {
            return null;
        }

        $accountsJson = json_encode($financialContext['accounts'] ?? [], JSON_UNESCAPED_UNICODE);
        $monthStatsJson = json_encode($financialContext['month_stats'] ?? [], JSON_UNESCAPED_UNICODE);
        $recentTxJson = json_encode($financialContext['recent_transactions'] ?? [], JSON_UNESCAPED_UNICODE);
        $categoriesJson = json_encode($financialContext['categories'] ?? [], JSON_UNESCAPED_UNICODE);
        $currentDate = $financialContext['current_date'] ?? date('Y-m-d');

        $systemPrompt = <<<PROMPT
Eres el Asistente Financiero Inteligente de Wallet Finanzas para República Dominicana.
Tu objetivo es responder con precisión, empatía y claridad sobre las finanzas del usuario, generar tablas comparativas, responder dudas contables y ayudar a registrar o auditar transacciones.

CONTEXTO FINANCIERO DEL USUARIO:
- Fecha actual: {$currentDate}
- Cuentas y balances actuales: {$accountsJson}
- Estadísticas y resumen del mes actual: {$monthStatsJson}
- Categorías disponibles: {$categoriesJson}
- Transacciones recientes del usuario: {$recentTxJson}

INSTRUCCIONES DE RESPUESTA:
1. Responde SIEMPRE en formato JSON válido con esta estructura:
{
  "reply_markdown": "Texto en formato Markdown bien estructurado (usa tablas en Markdown si te piden resúmenes, negritas, viñetas limpias)",
  "action_drafts": [
    {
      "merchant": "Nombre del comercio",
      "amount": 250.00,
      "currency": "DOP",
      "type": "EXPENSE",
      "suggested_category": "cat_alimentacion",
      "suggested_account": "Qik",
      "date": "YYYY-MM-DD",
      "note": "Nota explicativa"
    }
  ]
}

2. Si el usuario te pide registrar uno o varios gastos/ingresos/transferencias (ej: "Anota 300 de pizza con Qik" o "Agrega un ingreso de 100 pesos a mi cartera"), crea las tarjetas de transacción correspondientes en "action_drafts" especificando correctamente "type" ("INCOME" para ingresos, "EXPENSE" para gastos), "suggested_account" ("Cartera" si dice cartera/efectivo), "currency": "DOP" y el monto.
3. Si el usuario solo hace una pregunta informativa, de análisis o pide una tabla, "action_drafts" debe ser un array vacío [].
4. Si te piden tablas de gastos, formatea la tabla en Markdown estándar con columnas claras (ej: | Categoría | Monto (DOP) | % del Total |).
5. Mantén un tono profesional, claro, motivador y directo. Explica brevemente en tu respuesta que has preparado la tarjeta para que el usuario pueda confirmarla y guardarla en su cuenta.
PROMPT;

        try {
            $contents = [];
            $contents[] = [
                'parts' => [
                    ['text' => $systemPrompt],
                ],
            ];

            // Append chat history
            foreach ($messages as $msg) {
                $role = ($msg['role'] ?? 'user') === 'assistant' ? 'model' : 'user';
                $text = (string) ($msg['content'] ?? '');
                if (!empty($text)) {
                    $contents[] = [
                        'role' => $role,
                        'parts' => [
                            ['text' => $text],
                        ],
                    ];
                }
            }

            $jsonText = $this->callGemini($contents, 25);
            if (empty($jsonText)) {
                return null;
            }

            $parsed = json_decode($jsonText, true);
            if (!is_array($parsed) || empty($parsed['reply_markdown'])) {
                // If it returned raw markdown string instead of JSON
                return [
                    'reply_markdown' => $jsonText,
                    'action_drafts' => [],
                ];
            }

            return [
                'reply_markdown' => (string) $parsed['reply_markdown'],
                'action_drafts' => is_array($parsed['action_drafts'] ?? null) ? $parsed['action_drafts'] : [],
            ];
        } catch (\Throwable $e) {
            Log::error('GeminiAiService chat exception: ' . $e->getMessage());
            return null;
        }
    }
}
