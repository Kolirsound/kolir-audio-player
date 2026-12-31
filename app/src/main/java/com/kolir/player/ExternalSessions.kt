// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/**
 * Какие аудиосессии других приложений сейчас открыты и к каким из них нужен эквалайзер.
 * Без Android, поэтому проверяется юнит-тестами.
 *
 * Режим всего звука использует общую сессию 0. Тогда отдельные сессии не обрабатываются, иначе EQ
 * применился бы дважды, а пока играет сам KOLIR Player, у которого свой EQ, общая сессия освобождается.
 */
class ExternalSessions(private val ownPackage: String) {

    companion object {
        const val GLOBAL_SESSION = 0
    }

    private val sessions = LinkedHashMap<Int, String>()

    var allSound = false
    var ownPlaying = false

    /** Возвращает true, если состав сессий изменился. */
    fun open(session: Int, packageName: String?): Boolean {
        if (session <= GLOBAL_SESSION || packageName == ownPackage) return false
        val name = packageName.orEmpty()
        if (sessions[session] == name) return false
        sessions[session] = name
        return true
    }

    fun close(session: Int): Boolean = sessions.remove(session) != null

    fun targets(): Set<Int> = when {
        !allSound -> sessions.keys.toSet()
        ownPlaying -> emptySet()
        else -> setOf(GLOBAL_SESSION)
    }

    fun packages(): List<String> = sessions.values.filter { it.isNotEmpty() }.distinct()
}
