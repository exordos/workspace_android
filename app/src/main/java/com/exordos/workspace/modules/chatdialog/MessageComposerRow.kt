package com.exordos.workspace.modules.chatdialog

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exordos.workspace.R
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@Composable
internal fun MessageComposerRow(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onSend: () -> Unit,
    sendDescription: String,
    canSend: Boolean,
    modifier: Modifier = Modifier,
    inputModifier: Modifier = Modifier,
    sendModifier: Modifier = Modifier,
    inputEnabled: Boolean = true,
    placeholder: String? = null,
    @DrawableRes sendIcon: Int = R.drawable.send,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    leadingContent: @Composable () -> Unit = {},
) {
    val colors = LocalWorkspaceColorsPalette.current
    val textStyle = TextStyle(color = colors.textHeaders, fontSize = 16.sp, fontFamily = InterFontFamily)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface)
            .padding(start = 4.dp, top = 8.dp, end = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .padding(end = 12.dp)
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.background, RoundedCornerShape(8.dp))
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leadingContent()
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = inputEnabled,
                textStyle = textStyle,
                cursorBrush = SolidColor(colors.textHeaders),
                maxLines = 4,
                modifier = inputModifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp),
                visualTransformation = visualTransformation,
                decorationBox = { field ->
                    Box {
                        if (value.text.isEmpty() && placeholder != null) {
                            Text(placeholder, style = textStyle.copy(color = colors.textAdditional50))
                        }
                        field()
                    }
                },
            )
        }
        Button(
            enabled = canSend,
            onClick = onSend,
            modifier = sendModifier.size(48.dp),
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.primary,
                contentColor = colors.onPrimary,
            ),
        ) {
            Icon(painterResource(sendIcon), sendDescription, Modifier.size(24.dp))
        }
    }
}
