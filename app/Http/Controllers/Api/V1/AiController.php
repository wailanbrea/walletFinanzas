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

    /**
     * Chat interactivo financiero con Gemini.
     */
    public function chat(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'messages' => ['required', 'array', 'min:1'],
            'messages.*.role' => ['required', 'string', 'in:user,assistant,model'],
            'messages.*.content' => ['required', 'string', 'max:2000'],
        ]);

        $user = $request->user();

        // 1. Cuentas del usuario
        $accounts = $user->accounts()->where('is_deleted', false)->get(['id', 'name', 'type', 'balance', 'currency', 'card_last_four'])->toArray();

        // 2. Categorías
        $categories = \Illuminate\Support\Facades\DB::table('categories')
            ->where(function ($q) use ($user) {
                $q->where('user_id', $user->id)->orWhereNull('user_id');
            })
            ->where('is_deleted', false)
            ->pluck('name', 'id')
            ->toArray();

        // 3. Estadísticas de este mes
        $currentMonth = date('Y-m');
        $monthlyTransactions = $user->transactions()
            ->where('occurred_at', 'LIKE', "{$currentMonth}%")
            ->where('status', '!=', 'cancelled')
            ->get();

        $totalExpenses = $monthlyTransactions->filter(fn ($t) => $t->amount < 0)->sum(fn ($t) => abs($t->amount)) / 100.0;
        $totalIncomes = $monthlyTransactions->filter(fn ($t) => $t->amount > 0)->sum(fn ($t) => abs($t->amount)) / 100.0;

        $monthStats = [
            'month' => $currentMonth,
            'total_expenses_dop' => $totalExpenses,
            'total_incomes_dop' => $totalIncomes,
            'transactions_count' => $monthlyTransactions->count(),
        ];

        // 4. Transacciones recientes
        $recentTransactions = $user->transactions()
            ->with(['account:id,name'])
            ->orderBy('occurred_at', 'desc')
            ->limit(40)
            ->get()
            ->map(function ($tx) use ($categories) {
                $categoryName = $categories[$tx->category_id] ?? 'Sin categoría';
                return [
                    'date' => substr((string) $tx->occurred_at, 0, 10),
                    'description' => $tx->description,
                    'amount' => abs($tx->amount) / 100.0,
                    'currency' => $tx->currency,
                    'account' => $tx->account?->name ?? 'Cuenta',
                    'category' => $categoryName,
                    'type' => $tx->amount >= 0 ? 'INCOME' : 'EXPENSE',
                ];
            })
            ->toArray();

        $financialContext = [
            'current_date' => date('Y-m-d'),
            'accounts' => $accounts,
            'month_stats' => $monthStats,
            'recent_transactions' => $recentTransactions,
            'categories' => $categories,
        ];

        $chatResponse = $this->gemini->chat($validated['messages'], $financialContext);

        if ($chatResponse === null) {
            return response()->json([
                'message' => 'El asistente de IA no pudo procesar la consulta en este momento.',
                'code' => 'ai_chat_error',
            ], 503);
        }

        // Formatear borradores de transacción sugeridos
        $formattedDrafts = [];
        foreach ($chatResponse['action_drafts'] ?? [] as $draft) {
            $matchedAccountId = null;
            if (!empty($draft['suggested_account'])) {
                $matched = $user->accounts()->where('name', 'LIKE', '%' . $draft['suggested_account'] . '%')->first();
                $matchedAccountId = $matched?->id;
            }

            $formattedDrafts[] = [
                'merchant' => $draft['merchant'] ?? '',
                'amount' => (int) round(($draft['amount'] ?? 0) * 100),
                'amount_decimal' => (float) ($draft['amount'] ?? 0),
                'currency' => $draft['currency'] ?? 'DOP',
                'type' => $draft['type'] ?? 'EXPENSE',
                'date' => $draft['date'] ?? date('Y-m-d'),
                'category_id' => $draft['suggested_category'] ?? 'cat_otros',
                'account_id' => $matchedAccountId,
                'note' => $draft['note'] ?? $draft['merchant'] ?? '',
            ];
        }

        return response()->json([
            'data' => [
                'reply_markdown' => $chatResponse['reply_markdown'],
                'action_drafts' => $formattedDrafts,
            ],
        ]);
    }
}
