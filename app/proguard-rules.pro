# smbj 的可选桌面功能：Android 无 JGSS，且本应用仅启用 NTLM；事件订阅不使用 EL 条件。
-dontwarn org.ietf.jgss.**
-dontwarn javax.el.**

# MBassador 通过运行时注解发现 SMB 连接事件处理方法。
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keep @interface net.engio.mbassy.listener.Handler
-keepclassmembers class com.hierynomus.** {
    @net.engio.mbassy.listener.Handler <methods>;
}

# Handler.invocation 的默认类型由 SubscriptionFactory.getConstructor 反射实例化。
-keep,allowobfuscation class net.engio.mbassy.dispatch.ReflectiveHandlerInvocation {
    public <init>(net.engio.mbassy.subscription.SubscriptionContext);
}
