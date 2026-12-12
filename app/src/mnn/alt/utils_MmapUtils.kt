// Created by ruoyi.sjd on 2025/6/20.
// Copyright (c) 2024 Alibaba Group Holding Limited All rights reserved.

package com.alibaba.mnnllm.android.utils

import java.io.File

object MmapUtils {

    fun clearMmapCache(modelId: String):Boolean {
        return DownloadFileUtils.deleteDirectoryRecursively(File(getMmapDir(modelId)))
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
        val isModelScope = modelId.startsWith(ModelSources.sourceModelScope)
        val isModelers = modelId.startsWith(ModelSources.sourceModelers)
        val isHuggingFace = modelId.startsWith(ModelSources.sourceHuffingFace)
        if (isModelers || isHuggingFace || isModelScope) {
            newModelId = modelId.substring(modelId.indexOf("/") + 1)
        }
        if (newModelId.startsWith("MNN/")) {
            newModelId = newModelId.replace("MNN/", "taobao-mnn/")
        }
        var rootCacheDir =
            (McnEnv.filesDir ?: java.io.File("/data/user/0/com.xundao.yongwuzhijing/files")).toString() + "/tmps/" + 
                newModelId
            .replace("/".toRegex(), "_")
        if (isModelScope) {
            rootCacheDir = "$rootCacheDir/modelscope"
        } else if (isModelers) {
            rootCacheDir = "$rootCacheDir/modelers"
        }
        return rootCacheDir
    }
}