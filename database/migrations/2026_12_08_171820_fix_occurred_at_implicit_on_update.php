<?php

use Illuminate\Database\Migrations\Migration;
use Illuminate\Support\Facades\DB;

return new class extends Migration
{
    /**
     * transactions.occurred_at se creó como TIMESTAMP y, con
     * explicit_defaults_for_timestamp=OFF en MariaDB, quedó con los
     * atributos implícitos DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP:
     * cualquier UPDATE a la fila reposicionaba la fecha del movimiento.
     * Se redefine como DATETIME NOT NULL, que no tiene inicialización
     * implícita ni conversión por zona horaria.
     */
    public function up(): void
    {
        if (in_array(DB::getDriverName(), ['mysql', 'mariadb'], true)) {
            DB::statement('ALTER TABLE transactions MODIFY occurred_at DATETIME NOT NULL');
        }
    }

    public function down(): void
    {
        // Restaura la definición previa a la migración (incluye el
        // ON UPDATE implícito original generado por MariaDB).
        if (in_array(DB::getDriverName(), ['mysql', 'mariadb'], true)) {
            DB::statement('ALTER TABLE transactions MODIFY occurred_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP');
        }
    }
};
