package com.clonemyapp.adapters

import com.clonemyapp.domain.SourceSummary

/** SAF file-pick seam: hands the shell a mined source summary. Implemented in Task 12. */
interface SafAdapter {
    fun openApk(onPicked: (SourceSummary) -> Unit)
}
