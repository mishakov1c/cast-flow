// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Only safe explanations belong in the UI, never provider exceptions or links. */
class Problem(explanation: String) : IOException(explanation) {
    companion object {
        const val LINK = "Нужна прямая HTTPS-ссылка на RSS, без логина и пароля."
        const val XML = "Лента повреждена или загрузилась не полностью. Попробуйте ещё раз."
        const val FORMAT = "Это не лента RSS 2.0. Скопируйте RSS-ссылку на подкаст, а не адрес его страницы."
        const val UNSAFE = "Лента содержит неподдерживаемые XML-объявления."
        const val EMPTY = "В ленте нет выпусков с доступным аудио по HTTPS."
        const val ENCODING = "Кодировка ленты не UTF-8. Проверьте RSS-ссылку."
        const val LIMIT = "Лента слишком большая. Предел распакованного RSS — 32 МиБ."
        const val XML_LIMIT = "XML ленты слишком сложный для безопасного чтения."
        const val WAIT = "Сервер долго не отвечает. Попробуйте ещё раз."
        const val OFFLINE = "Нет связи с сервером. Проверьте интернет и адрес ленты."
        const val AUDIO = "Не удалось воспроизвести выпуск. Проверьте интернет или выберите другой."
        const val DB = "Не удалось сохранить подписку. Проверьте свободное место."
        const val DUPLICATE = "Эта подписка уже есть."
        const val PLAYBACK_SERVICE = "Не удалось запустить плеер. Откройте Castflow и попробуйте снова."
        const val BUSY = "Не удалось включить звук. Попробуйте после звонка или другого проигрывателя."

        fun message(error: Exception, fallback: String): String = when (error) {
            is Problem -> error.message ?: fallback
            is SocketTimeoutException -> WAIT
            is UnknownHostException -> OFFLINE
            is SSLException -> "Не удалось установить безопасное соединение с сервером."
            else -> fallback
        }
    }
}
