package com.ldjx.accountmanager

/**
 * 厂商 WebView 兼容模式的会话入口。
 *
 * 与 [AccountWebActivity] 同一实现，但在 Manifest 中单独声明为
 * android:process=":session"——会话页运行于独立进程，配合
 * WebView.setDataDirectorySuffix 实现按账号的数据目录隔离。
 *
 * 说明：activity-alias 的 android:process 在部分 AGP manifest 合并链路中
 * 会丢失（实测华为设备上 alias 落回主进程），因此使用独立真实 Activity 类。
 */
class AccountWebActivityCompat : AccountWebActivity()
