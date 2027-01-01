// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/** Объясняет по счётчикам журнала, почему прерывался звук и что делать. Без Android: проверяется юнит-тестами. */
object SoundDiagnosis {

    /** [headphones] — Bluetooth-устройство, в которое играла музыка; null, если играли не через Bluetooth. */
    fun text(stalls: Int, dropouts: Int, losses: Int, headphones: String?): String {
        val causes = ArrayList<String>()
        if (stalls > 0) causes += "Не хватало интернета: ${times(stalls)}. Поможет больший запас радио."
        if (dropouts > 0) causes += "Телефон не успевал подавать звук: ${times(dropouts)}. Запас звука уже увеличен."
        if (losses > 0) {
            causes += "Наушники теряли связь с телефоном: ${times(losses)}. Держите телефон ближе и проверьте их заряд."
        }
        if (causes.isEmpty() && headphones != null) {
            causes += "Плеер отдавал звук без перерывов. Если в «$headphones» он всё равно прерывается, дело в связи " +
                "телефона с ними: смените кодек в настройках Bluetooth или проверьте их с другим телефоном."
        }
        return causes.joinToString("\n")
    }

    fun times(n: Int): String {
        val few = n % 10 in 2..4 && n % 100 !in 12..14
        return "$n ${if (few) "раза" else "раз"}"
    }
}
