package dev.purefps.core;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Journal du mod : chaque problème est écrit une seule fois par étape, pour rester lisible
 * même si l'erreur se répète à chaque image.
 */
public final class MashLog {

    private static final Logger LOGGER = LogManager.getLogger("MashClient");
    private static final Set<String> SEEN = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private MashLog() {
    }

    public static void warnOnce(String step, Throwable cause) {
        if (SEEN.add(step)) {
            LOGGER.warn("{} : {}", step, cause == null ? "échec" : cause.toString(), cause);
        }
    }

    public static void info(String message) {
        LOGGER.info(message);
    }
}
