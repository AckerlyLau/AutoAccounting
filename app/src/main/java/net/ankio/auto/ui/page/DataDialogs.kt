/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.dialog.BottomSheetDialogBuilder
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.ImagePreview
import net.ankio.auto.ui.screen.common.displayCurrencyCode
import net.ankio.auto.ui.utils.LoadingUtils
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel

/** 原始数据与账单缓冲区共用的查看、测试和规则编辑入口。 */
internal class DataDialogs(private val host: ComposePage) {
    private fun details() = with(host) {
        BaseSheetDialog.create<BottomSheetDialogBuilder>(requireContext())
            .setTitle(getString(R.string.buffer_details))
            .setNegativeButton(getString(R.string.close)) { _, _ -> }
    }

    /** 本地旧单或一木来源没有通知原文，用带标签的只读详情，避免直接展示序列化字段。 */
    fun summary(bill: BillInfoModel) = with(host) {
        val text = buildList {
            fun line(label: Int, value: String) {
                if (value.isNotBlank()) add("${getString(label)}  $value")
            }
            val direction = when (BillTool.getType(bill.type)) {
                BillType.Income -> R.string.float_income
                BillType.Expend -> R.string.float_expend
                else -> R.string.bill_result_transfer
            }
            line(direction, "${BillTool.formatAmount(bill.money)} ${bill.displayCurrencyCode()}".trim())
            line(R.string.be_label_category, bill.cateName)
            line(R.string.be_label_time, DateUtils.stampToDate(bill.time))
            line(R.string.book_info_label, bill.bookName)
            line(R.string.be_label_account, listOf(bill.accountNameFrom, bill.accountNameTo).filter(String::isNotBlank).joinToString(" → "))
            line(R.string.type_shop, bill.shopName)
            line(R.string.type_item, bill.shopItem)
            line(R.string.float_remark, bill.remark)
            line(R.string.be_label_tags, bill.getTagList().joinToString(" · "))
            line(R.string.bill_detail_channel, bill.channel)
            line(R.string.title_rule, bill.ruleName)
        }.joinToString("\n")

        details().setMessage(text).show()
    }

    fun testRule(item: AppDataModel, readOnly: Boolean = false) = with(host) {
        lifecycleScope.launch {
            val loading = LoadingUtils(requireContext())
            try {
                loading.show(R.string.rule_testing)
                val input = if (PrefManager.aiVisionRecognition && item.image.isNotBlank()) item.image else item.data
                val result = JsAPI.analysis(item.type, input, item.app, fromAppData = true, manual = true)
                result.data?.let {
                    val bill = it.parentInfoModel ?: it.billInfoModel
                    if (readOnly) details().addContent {
                        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                            BillRow(bill, container = false, detailed = true)
                        }
                    }.show()
                    else BaseSheetDialog.create<BillEditorDialog>(requireContext())
                        .setBillInfo(bill)
                        .setOnConfirm { }.setOnCancel { _ -> }.show()
                } ?: ToastUtils.error(R.string.no_rule_hint)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ToastUtils.error(R.string.rule_test_failed)
            } finally {
                loading.close()
            }
        }
    }

    fun content(item: AppDataModel) = with(host) {
        BaseSheetDialog.create<BottomSheetDialogBuilder>(requireContext())
            .setTitle(getString(R.string.content_title))
            .setMessage(item.data)
            .setNegativeButton(getString(R.string.cancel_msg)) { _, _ -> }
            .setPositiveButton(getString(R.string.copy)) { _, _ ->
                SystemUtils.copyToClipboard(item.data)
                ToastUtils.info(R.string.copy_command_success)
            }.show()
    }

    fun image(item: AppDataModel) = with(host) {
        BaseSheetDialog.create<BottomSheetDialogBuilder>(requireContext())
            .setTitle(getString(R.string.image_preview_title))
            .addContent { ImagePreview(item.image) }
            .setNegativeButton(getString(R.string.cancel_msg)) { _, _ -> }.show()
    }

    fun createRule(item: AppDataModel) = with(host) {
        appNav().navigate(R.id.RuleEditV3Page, Bundle().apply { putString("data", Gson().toJson(item)) })
    }
}
