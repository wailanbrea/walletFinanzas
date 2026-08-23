<?php

namespace App\Http\Controllers\Api\V1;

use App\Http\Controllers\Controller;
use App\Services\GeminiAiService;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;

class AiController extends Controller
{
    public function __construct(
        private readonly GeminiAiService $gemini
    ) {}

    /**
     * Escanea una imagen de recibo o factura y devuelve un borrador de transacción estructurado.
     */
    public function scanReceipt(Request $request): JsonResponse
    {
        $request->validate([
            'image' => ['required', 'file', 'mimes:jpeg,jpg,png,webp', 'max:5120'], // máx 5MB
        ]);

        $file = $request->file('image');
        $imageBytes = file_get_contents($file->getRealPath());
        $mimeType = $file->getMimeType() ?: 'image/jpeg';

        $draft = $this->gemini->scanReceipt($imageBytes, $mimeType);

        if ($draft === null) {
            return response()->json([
                'message' => 'No se pudo extraer información financiera clara del recibo.',
                'code' => 'ai_receipt_unreadable',
            ], 422);
        }

        // Buscar cuentas del usuario para sugerir match por últimos 4 dígitos
        $matchedAccountId = null;
        if (!empty($draft['card_last_four'])) {
            $matchedAccount = $request->user()->accounts()
                ->where('card_last_four', $draft['card_last_four'])
                ->first();
            $matchedAccountId = $matchedAccount?->id;
        }

        return response()->json([
            'data' => [
                'merchant' => $draft['merchant'] ?? '',
                'amount' => (int) round(($draft['amount'] ?? 0) * 100), // en centavos
                'amount_decimal' => (float) ($draft['amount'] ?? 0),
                'currency' => $draft['currency'] ?? 'DOP',
                'type' => $draft['type'] ?? 'EXPENSE',
                'date' => $draft['date'] ?? date('Y-m-d'),
                'category_id' => $draft['suggested_category'] ?? 'cat_otros',
                'account_id' => $matchedAccountId,
                'card_last_four' => $draft['card_last_four'] ?? null,
                'note' => $draft['note'] ?? $draft['merchant'] ?? '',
                'confidence' => $draft['confidence'] ?? 0.9,
            ],
        ]);
    }

    /**
     * Interpreta texto libre o dictado por voz para crear un borrador de transacción.
     */
    public function parseText(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'text' => ['required', 'string', 'min:3', 'max:500'],
        ]);

        $accounts = $request->user()->accounts()->pluck('name')->toArray();
        $categories = \Illuminate\Support\Facades\DB::table('categories')
            ->where(function ($q) use ($request) {
                $q->where('user_id', $request->user()->id)->orWhereNull('user_id');
            })
            ->where('is_deleted', false)
            ->pluck('name')
            ->toArray();

        $draft = $this->gemini->parseNaturalLanguage($validated['text'], $accounts, $categories);

        if ($draft === null) {
            return response()->json([
                'message' => 'No se pudo interpretar el comando o gasto.',
                'code' => 'ai_text_unintelligible',
            ], 422);
        }

        // Buscar account_id sugerido
        $matchedAccountId = null;
        if (!empty($draft['suggested_account'])) {
            $matchedAccount = $request->user()->accounts()
                ->where('name', 'LIKE', '%' . $draft['suggested_account'] . '%')
                ->first();
            $matchedAccountId = $matchedAccount?->id;
        }

        return response()->json([
            'data' => [
                'merchant' => $draft['merchant'] ?? '',
                'amount' => (int) round(($draft['amount'] ?? 0) * 100),
                'amount_decimal' => (float) ($draft['amount'] ?? 0),
                'currency' => $draft['currency'] ?? 'DOP',
                'type' => $draft['type'] ?? 'EXPENSE',
                'date' => $draft['date'] ?? date('Y-m-d'),
                'category_id' => $draft['suggested_category'] ?? 'cat_otros',
                'account_id' => $matchedAccountId,
                'note' => $draft['note'] ?? $draft['merchant'] ?? '',
            ],
        ]);
    }
}
