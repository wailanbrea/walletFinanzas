<?php

namespace Tests\Feature;

use App\Models\Account;
use App\Models\User;
use App\Services\FinancialEmailExtractor;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Laravel\Sanctum\Sanctum;
use Tests\TestCase;

class TransactionIdentityTest extends TestCase
{
    use RefreshDatabase;

    public function test_extracts_external_reference_from_paypal_banreservas_and_qik_texts(): void
    {
        $this->assertSame(
            '2LD727756Y863224U',
            FinancialEmailExtractor::extractExternalReference('Id. de transacción 2LD727756Y863224U Fecha 18 dic 2026')
        );
        $this->assertSame(
            '243737885289',
            FinancialEmailExtractor::extractExternalReference('TRANSFERENCIA ACH Ref. 243737885289 por RD$ 36,000.00')
        );
        $this->assertSame(
            'AUT123456',
            FinancialEmailExtractor::extractExternalReference('Compra aprobada. Autorización: AUT123456')
        );
    }

    public function test_same_external_ref_deduplicates_even_hours_apart(): void
    {
        $user = User::factory()->create();
        Sanctum::actingAs($user, ['wallet.write', 'wallet.read']);

        $account = Account::create([
            'id' => (string) Str::uuid(),
            'user_id' => $user->id,
            'name' => 'PayPal',
            'type' => 'BANK',
            'currency' => 'USD',
            'balance' => 10000,
            'is_active' => true,
        ]);

        $first = $this->postJson('/api/v1/transactions', [
            'account_id' => $account->id,
            'idempotency_key' => 'email-auto:cand-1',
            'external_ref' => '2LD727756Y863224U',
            'source' => 'email',
            'amount' => -999,
            'currency' => 'USD',
            'description' => 'Epic Games',
            'timestamp' => '2026-12-22T10:00:00Z',
            'status' => 'completed',
        ])->assertCreated();

        $second = $this->postJson('/api/v1/transactions', [
            'account_id' => $account->id,
            'idempotency_key' => 'phone-uuid-9999',
            'external_ref' => '2LD727756Y863224U',
            'source' => 'notification',
            'amount' => -999,
            'currency' => 'USD',
            'description' => 'Epic Games Commerce',
            'timestamp' => '2026-12-22T14:30:00Z',
            'status' => 'completed',
        ])->assertOk();

        $this->assertSame($first->json('data.id'), $second->json('data.id'));
        $this->assertSame(9001, $account->refresh()->balance);
    }

    public function test_different_external_refs_allow_identical_amount_and_minute(): void
    {
        $user = User::factory()->create();
        Sanctum::actingAs($user, ['wallet.write', 'wallet.read']);

        $account = Account::create([
            'id' => (string) Str::uuid(),
            'user_id' => $user->id,
            'name' => 'Qik Tarjeta de Crédito',
            'type' => 'CREDIT_CARD',
            'currency' => 'DOP',
            'balance' => 0,
            'is_active' => true,
        ]);

        $first = $this->postJson('/api/v1/transactions', [
            'account_id' => $account->id,
            'idempotency_key' => 'tx-coffee-1',
            'external_ref' => 'AUT000111',
            'source' => 'notification',
            'amount' => -25000,
            'currency' => 'DOP',
            'description' => 'Cafe Santo Domingo',
            'timestamp' => '2026-12-22T12:00:00Z',
            'status' => 'completed',
        ])->assertCreated();

        $second = $this->postJson('/api/v1/transactions', [
            'account_id' => $account->id,
            'idempotency_key' => 'tx-coffee-2',
            'external_ref' => 'AUT000222',
            'source' => 'email',
            'amount' => -25000,
            'currency' => 'DOP',
            'description' => 'Cafe Santo Domingo',
            'timestamp' => '2026-12-22T12:00:30Z',
            'status' => 'completed',
        ])->assertCreated();

        $this->assertNotSame($first->json('data.id'), $second->json('data.id'));
        $this->assertSame(-50000, $account->refresh()->balance);
    }
}
