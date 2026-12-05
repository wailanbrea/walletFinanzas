<?php

namespace App\Models;

use Illuminate\Database\Eloquent\Concerns\HasUuids;
use Illuminate\Database\Eloquent\Factories\HasFactory;
use Illuminate\Database\Eloquent\Model;
use Illuminate\Database\Eloquent\Relations\BelongsTo;
use Illuminate\Database\Eloquent\Relations\HasMany;

class Account extends Model
{
    use HasFactory, HasUuids;

    protected $fillable = [
        'id',
        'user_id',
        'name',
        'type',
        'balance',
        'credit_limit',
        'currency',
        'institution_name',
        'country_code',
        'card_last_four',
        'opening_balance',
        'provider_available_balance',
        'provider_total_balance',
        'balance_difference',
        'balance_updated_at',
        'is_active',
    ];

    protected function casts(): array
    {
        return [
            'balance' => 'integer',
            'opening_balance' => 'integer',
            'provider_available_balance' => 'integer',
            'provider_total_balance' => 'integer',
            'balance_difference' => 'integer',
            'balance_updated_at' => 'immutable_datetime',
            'credit_limit' => 'integer',
            'is_active' => 'boolean',
        ];
    }

    public function transactions(): HasMany
    {
        return $this->hasMany(Transaction::class);
    }

    public function user(): BelongsTo
    {
        return $this->belongsTo(User::class);
    }
}
