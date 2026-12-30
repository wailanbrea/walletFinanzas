<?php

namespace App\Http\Controllers\Api\V1;

use App\Http\Controllers\Controller;
use App\Http\Requests\Api\V1\StoreTransactionRequest;
use App\Http\Resources\Api\V1\TransactionResource;
use App\Models\Account;
use App\Models\Transaction;
use App\Models\WalletSyncResource;
use Carbon\CarbonImmutable;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Validation\Rule;
use Illuminate\Validation\ValidationException;
use Symfony\Component\HttpFoundation\Response;

class TransactionController extends Controller
{
    /**
     * Exporta los movimientos del usuario autenticado como CSV descargable.
     *
     * Filtros opcionales: account_id, from, to, currency.
     * Max 10 000 filas; aborta 400 si se excede.
     */
    public function exportCsv(Request $request): Response
    {
        $validated = $request->validate([
            'account_id' => ['nullable', 'string', 'max:255'],
            'from' => ['nullable', 'date'],
            'to' => ['nullable', 'date'],
            'currency' => ['nullable', 'string', 'size:3'],
        ]);

        $query = Transaction::query()
            ->where('user_id', $request->user()->id)
            ->with(['account'])
            ->when($validated['account_id'] ?? null, fn ($q, string $id) => $q->where('account_id', $id))
            ->when($validated['from'] ?? null, fn ($q, string $date) => $q->whereDate('occurred_at', '>=', $date))
            ->when($validated['to'] ?? null, fn ($q, string $date) => $q->whereDate('occurred_at', '<=', $date))
            ->when($validated['currency'] ?? null, fn ($q, string $cur) => $q->where('currency', $cur))
            ->orderBy('occurred_at', 'desc');

        $count = $query->count();
        if ($count > 10000) {
            abort(400, 'Demasiados movimientos. Ajusta los filtros para obtener 10 000 o menos.');
        }

        $transactions = $query->get();

        $lines = ["id,account_id,account_name,amount,currency,description,occurred_at,status"];
        foreach ($transactions as $tx) {
            $description = str_replace('"', '""', (string) $tx->description);
            $lines[] = sprintf(
                '%s,%s,"%s",%d,%s,"%s",%s,%s',
                $tx->id,
                $tx->account_id,
                str_replace('"', '""', (string) $tx->account->name),
                $tx->amount,
                $tx->currency,
                $description,
                $tx->occurred_at->format('Y-m-d\TH:i:s\Z'),
                $tx->status,
            );
        }

        $csv = "\xEF\xBB\xBF" . implode("\r\n", $lines) . "\r\n";

        return response($csv, 200, [
            'Content-Type' => 'text/csv; charset=utf-8',
            'Content-Disposition' => 'attachment; filename="transactions_' . date('Y-m-d') . '.csv"',
        ]);
    }

    public function index(Request $request): JsonResponse
    {
        $validated = $request->validate([
            'account_id' => ['nullable', 'string', 'max:255'],
            'updated_since' => ['nullable', 'date'],
            'cursor' => ['nullable', 'string'],
            'per_page' => ['nullable', 'integer', 'between:1,200'],
        ]);
        if (isset($validated['account_id'])) {
            $request->user()->accounts()->whereKey($validated['account_id'])->firstOrFail();
        }
        $transactions = Transaction::query()
            ->where('user_id', $request->user()->id)
            ->when($validated['account_id'] ?? null, fn ($query, string $accountId) => $query->where('account_id', $accountId))
            ->when($validated['updated_since'] ?? null, fn ($query, string $date) => $query->where('updated_at', '>', $date))
            ->orderBy('id')
            ->cursorPaginate($validated['per_page'] ?? 200, ['*'], 'cursor', $validated['cursor'] ?? null);

        return response()->json([
            'data' => TransactionResource::collection($transactions->items())->resolve($request),
            'meta' => ['next_cursor' => $transactions->nextCursor()?->encode()],
        ]);
    }

    public function store(StoreTransactionRequest $request): JsonResponse
    {
        $validated = $request->validated();
        if (isset($validated['category_id'])) {
            $categoryExists = (new WalletSyncResource)->setTable('categories')->newQuery()
                ->where('user_id', $request->user()->id)
                ->whereKey($validated['category_id'])
                ->where('is_deleted', false)
                ->exists();
            if (! $categoryExists) {
                throw ValidationException::withMessages([
                    'category_id' => ['La categoría no pertenece al usuario o fue eliminada.'],
                ]);
            }
        }

        try {
            [$transaction, $created] = DB::transaction(function () use ($request, $validated): array {
                $account = Account::query()
                    ->where('user_id', $request->user()->id)
                    ->whereKey($validated['account_id'])
                    ->lockForUpdate()
                    ->firstOrFail();

                $existing = Transaction::query()
                    ->where('user_id', $request->user()->id)
                    ->where('idempotency_key', $validated['idempotency_key'])
                    ->first();

                if ($existing) {
                    $this->ensureSameOperation($existing, $validated);

                    return [$existing, false];
                }

                $incomingExternalRef = isset($validated['external_ref']) && trim((string) $validated['external_ref']) !== ''
                    ? strtoupper(trim((string) $validated['external_ref']))
                    : null;
                $incomingSource = $validated['source'] ?? 'manual';
                $incomingFingerprint = isset($validated['fingerprint']) ? strtolower(trim((string) $validated['fingerprint'])) : null;

                // 1. Si trae referencia bancaria/PayPal real (external_ref), manda sobre todo:
                //    misma referencia => misma transacción (aunque llegue horas después).
                //    referencia distinta => transacciones distintas (nunca se fusionan).
                if ($incomingExternalRef !== null) {
                    $refMatch = Transaction::query()
                        ->where('user_id', $request->user()->id)
                        ->where('account_id', $account->id)
                        ->where('external_ref', $incomingExternalRef)
                        ->first();

                    if ($refMatch) {
                        return [$refMatch, false];
                    }
                } else {
                    // 2. Respaldo solo cuando NO hay external_ref entrante:
                    //    - Coincidencia exacta por fingerprint (si existe).
                    //    - O coincidencia contra email-auto:% que no tenga un external_ref distinto.
                    if ($incomingFingerprint !== null) {
                        $fpMatch = Transaction::query()
                            ->where('user_id', $request->user()->id)
                            ->where('fingerprint', $incomingFingerprint)
                            ->whereNull('external_ref')
                            ->first();

                        if ($fpMatch) {
                            return [$fpMatch, false];
                        }
                    }

                    if (! str_starts_with((string) $validated['idempotency_key'], 'email-auto:')) {
                        $occurredAt = CarbonImmutable::parse($validated['timestamp']);
                        $incomingAmount = (int) $validated['amount'];
                        $incomingDesc = strtolower(trim((string) ($validated['description'] ?? '')));
                        $isGenericDesc = $incomingDesc === '' || in_array($incomingDesc, [
                            'notificaciones', 'notificacion', 'consumo', 'compra', 'cargo', 'banco',
                        ], true);

                        $autoTwin = Transaction::query()
                            ->where('user_id', $request->user()->id)
                            ->where('account_id', $account->id)
                            ->where('idempotency_key', 'like', 'email-auto:%')
                            ->whereNull('external_ref')
                            ->whereBetween('occurred_at', [
                                $occurredAt->subMinutes(120)->format('Y-m-d H:i:s'),
                                $occurredAt->addMinutes(120)->format('Y-m-d H:i:s'),
                            ])
                            ->get()
                            ->first(function (Transaction $candidate) use ($incomingAmount, $occurredAt, $isGenericDesc): bool {
                                $candAmount = (int) $candidate->amount;
                                if (($candAmount < 0) !== ($incomingAmount < 0)) {
                                    return false;
                                }
                                if ($candAmount === $incomingAmount) {
                                    return true;
                                }
                                // Diferencia cambiaria/redondeo (<= 3%) entre correo email-auto
                                // y aviso bancario posterior (ej. Amazon USD vs DOP en tarjeta).
                                $diffRatio = abs($candAmount - $incomingAmount) / max(1, max(abs($candAmount), abs($incomingAmount)));
                                $minutesApart = abs($occurredAt->diffInMinutes(CarbonImmutable::parse($candidate->occurred_at)));
                                if ($diffRatio <= 0.03 && ($minutesApart <= 30 || ($isGenericDesc && $minutesApart <= 60))) {
                                    return true;
                                }

                                return false;
                            });

                        if ($autoTwin) {
                            return [$autoTwin, false];
                        }
                    }
                }

                if ($account->currency !== $validated['currency']) {
                    throw ValidationException::withMessages([
                        'currency' => ['La moneda del movimiento debe coincidir con la moneda de la cuenta.'],
                    ]);
                }

                $transaction = $account->transactions()->create([
                    'user_id' => $request->user()->id,
                    'idempotency_key' => $validated['idempotency_key'],
                    'external_ref' => $incomingExternalRef,
                    'amount' => $validated['amount'],
                    'currency' => $validated['currency'],
                    'description' => $validated['description'] ?? null,
                    'category_id' => $validated['category_id'] ?? null,
                    'debt_id' => $validated['debt_id'] ?? null,
                    'occurred_at' => $validated['timestamp'],
                    'status' => $validated['status'],
                    'source' => $incomingSource,
                    'fingerprint' => $incomingFingerprint,
                ]);

                $account->increment('balance', $validated['amount']);

                return [$transaction, true];
            });
        } catch (UniqueConstraintViolationException $exception) {
            $transaction = Transaction::query()
                ->where('user_id', $request->user()->id)
                ->where('idempotency_key', $validated['idempotency_key'])
                ->first();

            if (! $transaction) {
                throw $exception;
            }

            $this->ensureSameOperation($transaction, $validated);
            $created = false;
        }

        return response()->json([
            'data' => (new TransactionResource($transaction))->resolve($request),
        ], $created ? 201 : 200);
    }

    /**
     * Corrige un movimiento ya registrado. store() es deliberadamente inmutable -su
     * clave de idempotencia protege al reintento de corromper el importe-, asi que
     * editar necesita su propia puerta.
     *
     * El saldo de la cuenta se mueve por la diferencia, nunca se recalcula: sumar el
     * delta bajo bloqueo es lo unico que no se descuadra si entran dos ediciones a la vez.
     */
    public function update(Request $request, string $transaction): JsonResponse
    {
        $transaction = $this->resolveOwned($request, $transaction);

        $validated = $request->validate([
            'amount' => ['sometimes', 'integer', 'not_in:0', 'between:-9000000000000000,9000000000000000'],
            'description' => ['sometimes', 'nullable', 'string', 'max:500'],
            'category_id' => ['sometimes', 'nullable', 'string', 'max:100'],
            // Enviar null desata el movimiento de su deuda.
            'debt_id' => ['sometimes', 'nullable', 'string', 'max:100', 'regex:/^[A-Za-z0-9._:-]+$/'],
            'timestamp' => ['sometimes', 'date'],
            'status' => ['sometimes', Rule::in(['pending', 'completed', 'cancelled'])],
        ]);

        $this->assertCategoryBelongsToUser($request, $validated['category_id'] ?? null);

        $updated = DB::transaction(function () use ($request, $transaction, $validated): Transaction {
            $account = Account::query()
                ->where('user_id', $request->user()->id)
                ->whereKey($transaction->account_id)
                ->lockForUpdate()
                ->firstOrFail();

            $fresh = $transaction->newQuery()->whereKey($transaction->getKey())->lockForUpdate()->firstOrFail();
            $delta = array_key_exists('amount', $validated) ? $validated['amount'] - $fresh->amount : 0;

            $fresh->fill([
                'amount' => $validated['amount'] ?? $fresh->amount,
                'description' => array_key_exists('description', $validated) ? $validated['description'] : $fresh->description,
                'category_id' => array_key_exists('category_id', $validated) ? $validated['category_id'] : $fresh->category_id,
                'debt_id' => array_key_exists('debt_id', $validated) ? $validated['debt_id'] : $fresh->debt_id,
                'occurred_at' => $validated['timestamp'] ?? $fresh->occurred_at,
                'status' => $validated['status'] ?? $fresh->status,
            ])->save();

            if ($delta !== 0) {
                $account->increment('balance', $delta);
            }

            return $fresh;
        });

        return response()->json([
            'data' => (new TransactionResource($updated))->resolve($request),
        ]);
    }

    /**
     * Elimina el movimiento y devuelve su importe al saldo. Un borrado repetido
     * responde 204 igual: la app reintenta su cola y no debe atascarse porque el
     * servidor ya lo hubiera aplicado.
     */
    public function destroy(Request $request, string $transaction): JsonResponse
    {
        $transaction = $this->resolveOwned($request, $transaction);

        DB::transaction(function () use ($request, $transaction): void {
            $account = Account::query()
                ->where('user_id', $request->user()->id)
                ->whereKey($transaction->account_id)
                ->lockForUpdate()
                ->firstOrFail();

            $fresh = $transaction->newQuery()->whereKey($transaction->getKey())->lockForUpdate()->first();
            if (! $fresh) {
                return;
            }

            $account->decrement('balance', $fresh->amount);
            $fresh->delete();
        });

        return response()->json(status: 204);
    }

    /**
     * La app solo conoce el id que ella genero, que viaja como idempotency_key; el id
     * de la fila lo pone el servidor. Se acepta cualquiera de los dos para que un
     * cliente pueda corregir lo que subio sin tener que aprender el id remoto.
     */
    private function resolveOwned(Request $request, string $key): Transaction
    {
        return Transaction::query()
            ->where('user_id', $request->user()->id)
            ->where(fn ($query) => $query->where('idempotency_key', $key)->orWhere('id', $key))
            ->firstOr(fn () => abort(404));
    }

    private function assertCategoryBelongsToUser(Request $request, ?string $categoryId): void
    {
        if ($categoryId === null) {
            return;
        }

        $exists = (new WalletSyncResource)->setTable('categories')->newQuery()
            ->where('user_id', $request->user()->id)
            ->whereKey($categoryId)
            ->where('is_deleted', false)
            ->exists();

        if (! $exists) {
            throw ValidationException::withMessages([
                'category_id' => ['La categoría no pertenece al usuario o fue eliminada.'],
            ]);
        }
    }

    private function ensureSameOperation(Transaction $transaction, array $validated): void
    {
        $sameOperation = $transaction->account_id === $validated['account_id']
            && $transaction->amount === $validated['amount']
            && $transaction->currency === $validated['currency']
            && $transaction->description === ($validated['description'] ?? null)
            && $transaction->category_id === ($validated['category_id'] ?? null)
            // La deuda cuenta como parte de la operación. Sin esta línea, reenviar un
            // movimiento al que se le acababa de atar una deuda devolvía 200 «ya lo
            // tengo» y el vínculo se perdía en silencio: el cliente solo corrige por
            // PATCH cuando recibe un 409, así que nunca llegaba a intentarlo. El
            // resultado era que atar un gasto a una deuda no salía nunca del teléfono
            // donde se hizo, y el mismo mes mostraba dos totales de gasto distintos
            // según el aparato desde el que se mirara.
            && $transaction->debt_id === ($validated['debt_id'] ?? null)
            && $transaction->status === $validated['status']
            && $transaction->occurred_at->equalTo(CarbonImmutable::parse($validated['timestamp']));

        abort_unless($sameOperation, 409, 'La clave de idempotencia ya pertenece a otra operación.');
    }
}
