package ec0.android;

/** Minimal JNI bridge into libec0_android.so (100% of logic & UI lives in Pure Rust). */
public final class RustBridge {
    static {
        System.loadLibrary("ec0_android");
    }

    private RustBridge() {}

    public static native boolean shouldAutoStartOnBoot(String storeDir);
    public static native boolean pushClipboardToPc(String text);
    public static native boolean toggleFocusMode();
    public static native String routeQuickShare(boolean isPaired, String sharedText, String sharedUri);
    public static native String getStatusJson();
}
