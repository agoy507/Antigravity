package id.vern.antigravity.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * FORK (perbaikan login 2026-12-02): scope coroutine seumur PROSES aplikasi.
 *
 * Dipakai untuk pekerjaan yang HARUS tetap hidup walau Activity hancur/dibuat ulang
 * saat aplikasi ke background — khususnya proses login CLI (`agy acp --login`):
 * pengguna membuka browser untuk authorize, Activity bisa dihancurkan sistem
 * sementara itu; job login yang jalan di viewModelScope (terikat Activity) akan
 * dibatalkan, stdin proses CLI tertutup, dan CLI mati dengan "login cancelled".
 * Scope ini hanya mati bersama proses aplikasi (yang dijaga foreground service).
 */
object AppScope {
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
