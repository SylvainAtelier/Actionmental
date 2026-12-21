package com.actionmental.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.actionmental.core.action.Action
import com.actionmental.ui.components.AmLabel
import com.actionmental.ui.components.AmSecondaryButton
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors

/**
 * 多步编排：一列带序号的步骤，点一步改它，箭头调顺序（不只靠拖动），末尾加一步。
 * 要等做完的步骤标出来 —— 用户要知道「同步传完才会调接口」这件事是成立的。
 */
@Composable
fun SequenceSheet(
    steps: List<Action>,
    onEditStep: (Int) -> Unit,
    onAddStep: () -> Unit,
    onMove: (index: Int, by: Int) -> Unit,
    onRemove: (Int) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = amColors
    InputSheet(
        title = "多步编排",
        subtitle = "按一次快捷键，按顺序执行下面的动作",
        confirmText = "设为编排动作",
        confirmEnabled = steps.isNotEmpty(),
        footnote = "某步失败即停止，后面的步骤不再执行。同步、API 请求、Termux 后台命令会等做完再走下一步",
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    ) {
        if (steps.isEmpty()) {
            Text(
                "还没有步骤 · 先添加第一步，比如「文件夹同步」",
                style = AmType.secondary,
                color = c.inkMuted,
                modifier = Modifier.padding(vertical = AmSpace.s2),
            )
        }
        steps.forEachIndexed { index, step ->
            StepRow(
                index = index,
                step = step,
                last = index == steps.lastIndex,
                onEdit = { onEditStep(index) },
                onUp = { onMove(index, -1) }.takeIf { index > 0 },
                onDown = { onMove(index, 1) }.takeIf { index < steps.lastIndex },
                onRemove = { onRemove(index) },
            )
        }
        Spacer(Modifier.height(AmSpace.s1))
        AmSecondaryButton("添加步骤", onAddStep, modifier = Modifier.fillMaxWidth(), icon = Icons.Outlined.Add)
    }
}

/** 要等它做完才走下一步的动作：其余的动作返回即完成。 */
private fun waitsForEnd(step: Action): Boolean =
    step is Action.FolderSync || step is Action.HttpRequest || (step is Action.Termux && step.background)

@Composable
private fun StepRow(
    index: Int,
    step: Action,
    last: Boolean,
    onEdit: () -> Unit,
    onUp: (() -> Unit)?,
    onDown: (() -> Unit)?,
    onRemove: () -> Unit,
) {
    val c = amColors
    val shape = RoundedCornerShape(AmShape.key + 2.dp)
    Row(verticalAlignment = Alignment.Top) {
        // 序号与竖线：一眼看出先后，不靠读文字
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(28.dp)) {
            Box(
                Modifier
                    .padding(top = 14.dp)
                    .size(24.dp)
                    .background(c.ink, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text((index + 1).toString(), style = AmType.data, color = c.surface)
            }
            if (!last) Box(Modifier.width(2.dp).height(36.dp).background(c.line))
        }
        Spacer(Modifier.width(AmSpace.s1))
        Row(
            Modifier
                .weight(1f)
                .padding(bottom = AmSpace.s1)
                .clip(shape)
                .border(1.dp, c.line, shape)
                .background(c.surfaceSunken, shape)
                .clickable(role = Role.Button, onClickLabel = localize("编辑这一步"), onClick = onEdit)
                .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).defaultMinSize(minHeight = AmSpace.rowMin), verticalArrangement = Arrangement.Center) {
                Text(step.label, style = AmType.body, color = c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                step.detail?.let {
                    Text(it, style = AmType.data, color = c.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (waitsForEnd(step)) {
                    Spacer(Modifier.height(2.dp))
                    AmLabel("等待完成 · WAITS", color = c.inkMid)
                }
            }
            StepButton(Icons.Outlined.KeyboardArrowUp, "上移", onUp)
            StepButton(Icons.Outlined.KeyboardArrowDown, "下移", onDown)
            StepButton(Icons.Outlined.Delete, "删除这一步", onRemove)
        }
    }
}

@Composable
private fun StepButton(icon: ImageVector, description: String, onClick: (() -> Unit)?) {
    val c = amColors
    IconButton(onClick = { onClick?.invoke() }, enabled = onClick != null) {
        Icon(
            icon,
            contentDescription = localize(description),
            tint = if (onClick != null) c.inkMid else c.inkFaint,
            modifier = Modifier.size(20.dp),
        )
    }
}
