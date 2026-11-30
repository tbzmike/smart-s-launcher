package fr.neamar.kiss.freeform;

import java.lang.reflect.Method;

/** Task-local resource metrics only: never alters display geometry or system memory policy. */
final class FullscreenConfigRetention {
    private FullscreenConfigRetention() {}

    static boolean valid(int width, int height, int smallest) {
        return width > 0 && height > 0 && smallest > 0;
    }

    /** Prepare both methods before mutating the transaction; zero resets inherited metrics. */
    static void write(Class<?> transactionType, Class<?> tokenType, Object transaction,
                      Object token, int width, int height, int smallest) throws ReflectiveOperationException {
        if (!valid(width, height, smallest) && !(width == 0 && height == 0 && smallest == 0)) {
            throw new IllegalArgumentException("Incomplete resource metrics");
        }
        Method size = transactionType.getMethod("setScreenSizeDp", tokenType, int.class, int.class);
        Method minimum = transactionType.getMethod("setSmallestScreenWidthDp", tokenType, int.class);
        size.invoke(transaction, token, width, height);
        minimum.invoke(transaction, token, smallest);
    }

    /** Avoid a redundant existing-task launch when a parking transfer has already arrived. */
    static boolean needsLaunch(int sourceDisplay, int destinationDisplay) {
        return destinationDisplay == 0 || sourceDisplay != destinationDisplay;
    }
}
