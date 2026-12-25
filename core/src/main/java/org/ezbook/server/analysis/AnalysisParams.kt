package org.ezbook.server.analysis

data class AnalysisParams(
    val app: String,
    val type: String,
    val fromAppData: Boolean,
    val data: String,
    val image: String = "",
    /** 手动触发（如 OCR 手动触发）时为 true，此时 AI 识别不受开关限制 */
    val manual: Boolean = false
)
