package android.app;

public class ActivityThread {

    public static ActivityThread currentActivityThread() {
        throw new RuntimeException();
    }

    public Application getApplication() {
        throw new RuntimeException();
    }

    /** Hidden API; present on the device, declared here so the compile step can see it. */
    public static String currentProcessName() {
        throw new RuntimeException();
    }

    /** Hidden API; used by the app-side filter to reach a Context for Settings.Global. */
    public static Application currentApplication() {
        throw new RuntimeException();
    }
}
