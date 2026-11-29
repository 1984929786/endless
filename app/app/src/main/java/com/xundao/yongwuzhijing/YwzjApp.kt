package com.xundao.yongwuzhijing

import android.app.Application

/**
 * 永无止境 Application
 */
class YwzjApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Boot.trace(this, "YwzjApp.onCreate")
    }
}
