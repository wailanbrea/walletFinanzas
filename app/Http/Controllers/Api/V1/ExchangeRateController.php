<?php

namespace App\Http\Controllers\Api\V1;

use App\Http\Controllers\Controller;
use App\Services\DivisaRateService;
use Illuminate\Http\JsonResponse;
use Throwable;

class ExchangeRateController extends Controller
{
    public function __invoke(DivisaRateService $service): JsonResponse
    {
        try {
            return response()->json($service->currentRates());
        } catch (Throwable $e) {
            return response()->json([
                'message' => 'No se pudieron obtener las tasas de cambio en este momento.',
                'error' => $e->getMessage(),
            ], 503);
        }
    }
}
