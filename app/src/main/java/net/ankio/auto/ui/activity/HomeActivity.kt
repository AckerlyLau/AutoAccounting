/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import net.ankio.auto.ui.api.LocalAppNavigator
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import net.ankio.auto.service.BillNotification
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.R
import net.ankio.auto.ui.page.BillBufferPage
import net.ankio.auto.ui.api.BaseComposeActivity
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.dialog.UpdateDialog
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.nav.AppNavigatorOwner
import net.ankio.auto.ui.nav.ComposeNavigator
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.home.HomeScreen
import net.ankio.auto.ui.vm.HomeActivityVm
import net.ankio.auto.update.RuleUpdateHelper
import net.ankio.auto.utils.BillTool

class HomeActivity : BaseComposeActivity(), AppNavigatorOwner {
    private var navController: NavHostController? = null
    override val navigator: AppNavigator = ComposeNavigator { navController }

    private val vm: HomeActivityVm by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUpdateListeners()
        if (savedInstanceState == null) readNotification(intent)
    }

    private var syncRequested = false

    private var navigationToken = 0
    private var pendingNavigation by mutableStateOf<Pair<Int, BufferFilter>?>(null)

    private fun readNotification(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val filter = when (intent.action) {
            BillNotification.ACTION_RESULT -> BufferFilter.COMMITTED
            BillNotification.ACTION_REVIEW -> BufferFilter.PENDING_REVIEW
            BillNotification.ACTION_UNCOMMITTED -> BufferFilter.UNCOMMITTED
            BillNotification.ACTION_PENDING_SYNC -> null
            else -> return
        }
        intent.action = null
        if (filter == null) syncRequested = true
        else pendingNavigation = ++navigationToken to filter
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readNotification(intent)
        if (lifecycle.currentState == Lifecycle.State.RESUMED) syncIfRequested()
    }

    override fun onPostResume() {
        super.onPostResume()
        syncIfRequested()
    }

    private fun syncIfRequested() {
        if (!syncRequested) return
        syncRequested = false
        BillTool.syncBills()
    }

    /** 注册 VM 的 LiveData 观察，用于展示规则更新弹窗 */
    private fun setupUpdateListeners() {
        vm.ruleUpdateModel.observe(this) { model ->
            if (model == null) return@observe
            vm.consumeRuleUpdate()
            BaseSheetDialog.create<UpdateDialog>(this)
                .setUpdateModel(model)
                .setRuleTitle(getString(R.string.rule))
                .setOnClickUpdate {
                    lifecycleScope.launch {
                        RuleUpdateHelper.updateRule(this@HomeActivity, model)
                    }
                }
                .show()
        }
    }

    @Composable
    override fun Content() {
        val lifecycleOwner = LocalLifecycleOwner.current

        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        vm.startSyncUpdateTask()
                        YiMuSentinelCoordinator.shared.onResume()
                    }
                    Lifecycle.Event.ON_STOP -> vm.startAutoBackup()
                    else -> {}
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        val controller = rememberNavController()
        navController = controller
        // 导航图由 HomeScreen 安装。只消费前台最新的一次点击，同一筛选也能再次到达。
        val request = pendingNavigation
        LaunchedEffect(controller, request) {
            if (request != null) lifecycle.withResumed {
                if (pendingNavigation == request) {
                    navigator.navigate(R.id.billBufferPage, BillBufferPage.filterArgs(request.second))
                    pendingNavigation = null
                }
            }
        }
        CompositionLocalProvider(LocalAppNavigator provides navigator) { HomeScreen(controller) }
    }
}
