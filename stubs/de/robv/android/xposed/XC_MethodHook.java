package de.robv.android.xposed;
public abstract class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam p) throws Throwable {}
    public static class Unhook {
        public void unhook() {}
    }
    public static class MethodHookParam {
        public Object thisObject; public Object[] args;
        private Object result;
        public Object getResult(){return result;}
        public void setResult(Object r){result=r;}
    }
}
