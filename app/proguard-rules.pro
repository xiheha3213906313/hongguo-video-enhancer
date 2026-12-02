# LSPosed loads this class by its name in assets/xposed_init.
-keep class dev.hongguo.enhancer.ModuleEntry {
    public <init>();
    public void initZygote(de.robv.android.xposed.IXposedHookZygoteInit$StartupParam);
    public void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage$LoadPackageParam);
}
