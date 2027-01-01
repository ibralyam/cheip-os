    // build.sh appends this to IPackageManagerProxy. The engine did not hook the
    // package installer, so an app asking for its own sessions got
    // "Package does not belong to uid" and died.
    @ProxyMethod("getPackageInstaller")
    public static class GetPackageInstaller extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            final Object real = method.invoke(who, args);
            if (real == null) return null;
            Class<?> face = Class.forName("android.content.pm.IPackageInstaller");
            return java.lang.reflect.Proxy.newProxyInstance(face.getClassLoader(), new Class<?>[] {face},
                    (proxy, m, a) -> {
                        // the system only knows the host's name for this uid
                        MethodParameterUtils.replaceAllAppPkg(a);
                        try {
                            return m.invoke(real, a);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }
