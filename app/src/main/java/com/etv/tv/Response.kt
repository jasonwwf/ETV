package com.etv.tv

import okhttp3.Response
import okhttp3.ResponseBody


fun Response.bodyAlias(): ResponseBody? {
    return this.body
}

fun Response.codeAlias(): Int {
    return this.code
}

fun Response.headerAlias(name: String, defaultValue: String): String {
    return this.header(name, defaultValue) ?: defaultValue
}