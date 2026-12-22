<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('transactions', function (Blueprint $table): void {
            $table->string('external_ref', 120)->nullable()->after('idempotency_key');
            $table->string('source', 24)->default('manual')->after('status');
            $table->char('fingerprint', 64)->nullable()->after('source');

            $table->unique(['user_id', 'account_id', 'external_ref'], 'transactions_user_account_external_ref_unique');
            $table->index(['user_id', 'fingerprint'], 'transactions_user_fingerprint_index');
        });
    }

    public function down(): void
    {
        Schema::table('transactions', function (Blueprint $table): void {
            $table->dropUnique('transactions_user_account_external_ref_unique');
            $table->dropIndex('transactions_user_fingerprint_index');
            $table->dropColumn(['external_ref', 'source', 'fingerprint']);
        });
    }
};
