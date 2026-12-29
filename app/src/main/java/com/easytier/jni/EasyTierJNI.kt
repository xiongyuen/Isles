package com.easytier.jni

@androidx.annotation.Keep
internal object EasyTierJNI {
    init { System.loadLibrary("easytier_android_jni") }
    @JvmStatic external fun runNetworkInstance(config: String): Int
    @JvmStatic external fun setTunFd(instanceName: String, fd: Int): Int
    @JvmStatic external fun collectNetworkInfos(maxLength: Int): String?
    @JvmStatic external fun callJsonRpc(service: String, method: String, domain: String, payload: String): String?
    @JvmStatic external fun retainNetworkInstance(names: Array<String>): Int
}
