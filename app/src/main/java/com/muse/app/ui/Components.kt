package com.muse.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muse.design.LocalPalette
import com.muse.design.LocalMuseStyle
import com.muse.design.MuseRadius
import com.muse.llm.ModelProvider

@Composable
fun MuseField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    enabled: Boolean = true,
    secret: Boolean = false,
) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = singleLine,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = if (secret) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
        textStyle = TextStyle(
            color = palette.text,
            fontSize = 16.sp,
            lineHeight = 22.sp,
        ),
        cursorBrush = SolidColor(palette.mauve),
        modifier = modifier,
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(MuseRadius))
                    .background(palette.base)
                    .border(
                        1.dp,
                        if (style.isClaude) palette.surface1.copy(alpha = 0.85f) else palette.surface1,
                        RoundedCornerShape(MuseRadius),
                    )
                    .heightIn(min = 48.dp, max = 140.dp)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                if (value.isEmpty()) {
                    Text(placeholder, color = palette.overlay0, fontSize = 16.sp)
                }
                inner()
            }
        },
    )
}

@Composable
fun SectionLabel(text: String) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    Text(
        text = text,
        color = if (style.isClaude) palette.lavender else palette.subtext0,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = if (style.isClaude) 0.6.sp else 0.4.sp,
        modifier = Modifier.padding(bottom = 6.dp),
    )
}

@Composable
fun EmptyHint(title: String, body: String) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            color = palette.text,
            fontSize = if (style.isClaude) 26.sp else 22.sp,
            fontWeight = if (style.isClaude) FontWeight.Medium else FontWeight.SemiBold,
            fontFamily = style.brandSerif,
            letterSpacing = if (style.isClaude) 0.5.sp else 0.sp,
        )
        Spacer(Modifier.height(10.dp))
        Text(body, color = palette.subtext0, fontSize = 15.sp, lineHeight = 23.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderDropdown(
    selected: ModelProvider,
    onSelect: (ModelProvider) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth()
                .clip(RoundedCornerShape(MuseRadius))
                .background(palette.base)
                .border(
                    1.dp,
                    if (style.isClaude) palette.surface1.copy(alpha = 0.85f) else palette.surface1,
                    RoundedCornerShape(MuseRadius),
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(selected.label, color = palette.text, fontSize = 16.sp)
            Icon(
                imageVector = Icons.Outlined.ExpandMore,
                contentDescription = null,
                tint = palette.overlay1,
            )
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = palette.base,
        ) {
            ModelProvider.entries.forEach { p ->
                DropdownMenuItem(
                    text = {
                        Text(
                            p.label,
                            color = if (p == selected) palette.mauve else palette.text,
                            fontWeight = if (p == selected) FontWeight.Medium else FontWeight.Normal,
                        )
                    },
                    onClick = {
                        onSelect(p)
                        expanded = false
                    },
                )
            }
        }
    }
}

fun modelLabel(model: String): String = com.muse.llm.modelShortLabel(model)
