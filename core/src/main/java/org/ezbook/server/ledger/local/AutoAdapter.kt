/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package org.ezbook.server.ledger.local

import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.UriLauncher

import net.ankio.auto.constant.BookFeatures

import org.ezbook.server.db.model.BillInfoModel

class AutoAdapter(override val pkg: String = "com.ackerly.billbeacon") : ExternalLedger {
    override val capabilities = LedgerCapabilities(supportsSilentWrite = true)

    override val link: String
        get() = ""
    override val icon: String
        get() = ""
    override val desc: String
        get() = "仅将账单记录到烽火识账，不同步到任何记账软件。"
    override val name: String
        get() = "仅烽火识账"

    override val features: List<BookFeatures> get() {
        return BookFeatures.entries
    }

    override suspend fun syncBill(
        billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher
    ): LedgerSyncResult {
        return LedgerSyncResult(true, LedgerChannel.LOCAL)
    }

    override val sleepMs = 0L

}
