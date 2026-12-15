// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;

/** Messages can be displayed directly. Never pass through provider errors, links or credentials. */
final class Problem extends IOException {
    static final String LINK = "Нужна прямая HTTPS-ссылка на RSS, без логина и пароля.";
    static final String XML = "Лента повреждена или загрузилась не полностью. Попробуйте ещё раз.";
    static final String FORMAT = "Это не лента RSS 2.0. Скопируйте RSS-ссылку на подкаст, а не адрес его страницы.";
    static final String UNSAFE = "Лента содержит неподдерживаемые XML-объявления.";
    static final String EMPTY = "В ленте нет выпусков с доступным аудио по HTTPS.";
    static final String LIMIT = "Лента слишком большая. Нужен RSS до 8 МБ.";
    static final String WAIT = "Сервер долго не отвечает. Попробуйте ещё раз.";
    static final String OFFLINE = "Нет связи с сервером. Проверьте интернет и адрес ленты.";
    static final String AUDIO = "Не удалось воспроизвести выпуск. Проверьте интернет или выберите другой.";
    static final String DB = "Не удалось сохранить подписку. Проверьте свободное место.";
    static final String DUPLICATE = "Эта подписка уже есть.";
    static final String BUSY = "Не удалось включить звук. Попробуйте после звонка или другого проигрывателя.";

    Problem(String explanation) { super(explanation); }

    static String message(Exception ex, String fallback) {
        if (ex instanceof Problem) return ex.getMessage();
        if (ex instanceof SocketTimeoutException) return WAIT;
        if (ex instanceof UnknownHostException) return OFFLINE;
        if (ex instanceof SSLException) return "Не удалось установить безопасное соединение с сервером.";
        return fallback;
    }
}
