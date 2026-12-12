// Created by ruoyi.sjd on 2025/6/20.
// Copyright (c) 2024 Alibaba Group Holding Limited All rights reserved.

package com.alibaba.mnnllm.android.utils

import java.io.File
import com.alibaba.mnnllm.android.modelsettings.McnEnv

object MmapUtils {

    fun clearMmapCache(modelId: String):Boolean {
        return File(getMmapDir(modelId)).deleteRecursively()
    }

    fun getMmapDir(modelId: String): String {
        // Local models use a dedicated cache folder to avoid long/absolute path fragments under tmps
        if (modelId.startsWith("local/")) {
            val safeId = modelId.replace("/".toRegex(), "_")
            return (McnEnv.filesDir ?: java.io.File("/data/user/0/com.xundao.yongwuzhijing/files")).toString() + "/local_temps/" + safeId
        }
        if (modelId.startsWith("Builtin/")) {
            val safeId = modelId.replace("/".toRegex(), "_")
            return (McnEnv.filesDir ?: java.io.File("/data/user/0/com.xundao.yongwuzhijing/files")).toString() + "/builtin_temps/" + safeId
        }

        var newModelId = modelId
        if (newModelId.startsWith("MNN/")) {
            newModelId = newModelId.replace("MNN/", "taobao-mnn/")
        }
        return (McnEnv.filesDir
            ?: File("/data/user/0/com.xundao.yongwuzhijing/files")).toString() + "/tmps/" +
            newModelId.replace("/".toRegex(), "_")
    }
}