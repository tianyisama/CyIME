package com.kingzcheung.xime.ui

import android.view.View
import android.widget.EditText

/**
 * 测试输入框不参与自动填充。设备上装着会给每个输入框都出建议的自动填充服务时（12-15 的模拟器装了 t.fill/t.FakeFill，
 * 每个框给 3 个建议），键盘照规矩把候选栏让给自动填充建议，工具栏按钮就不在了：点「键盘调节」「手写」或菜单的测试
 * 全部报「找不到节点」（Compose 把它写成 "Failed to inject touch input"）。测自动填充建议栏本身的用例不要用这个。
 */
internal fun EditText.withoutAutofill(): EditText = apply {
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
}
