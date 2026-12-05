<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('accounts', function (Blueprint $table): void {
            $table->bigInteger('provider_available_balance')->nullable()->after('opening_balance');
            $table->bigInteger('provider_total_balance')->nullable()->after('provider_available_balance');
            $table->bigInteger('balance_difference')->nullable()->after('provider_total_balance');
            $table->timestamp('balance_updated_at')->nullable()->after('balance_difference');
        });
    }

    public function down(): void
    {
        Schema::table('accounts', function (Blueprint $table): void {
            $table->dropColumn([
                'provider_available_balance',
                'provider_total_balance',
                'balance_difference',
                'balance_updated_at',
            ]);
        });
    }
};
