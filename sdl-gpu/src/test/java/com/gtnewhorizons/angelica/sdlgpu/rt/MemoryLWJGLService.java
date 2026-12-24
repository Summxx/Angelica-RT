package com.gtnewhorizons.angelica.sdlgpu.rt;

import org.lwjgl.system.MemoryUtil;
import org.taumc.celeritas.lwjgl.LWJGLService;

import java.lang.reflect.Proxy;

/** Enough for Celeritas to write a mesh. Its memory calls have the names of LWJGL 3's, and it hears that GL can do everything. */
public final class MemoryLWJGLService {
    private MemoryLWJGLService() {}

    public static LWJGLService create() {
        return (LWJGLService) Proxy.newProxyInstance(LWJGLService.class.getClassLoader(), new Class<?>[] { LWJGLService.class }, (proxy, method, args) -> {
            final String name = method.getName();
            if (name.startsWith("mem") || name.startsWith("nmem")) return MemoryUtil.class.getMethod(name, method.getParameterTypes()).invoke(null, args);
            if (name.equals("getPointerSize")) return 8;
            if (method.getReturnType() == int.class) return Integer.MAX_VALUE;
            if (method.getReturnType() == String.class) return "";
            return method.getReturnType() == boolean.class ? true : null;
        });
    }
}
