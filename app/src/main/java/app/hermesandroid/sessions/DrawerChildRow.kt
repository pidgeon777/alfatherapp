package app.hermesandroid.sessions

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.hermesandroid.ui.theme.*

/** A verified tree edge supplied by the tree module. Null history = informative only, never normal chat/open. */
@Composable internal fun DrawerChildRow(layout: DrawerLayout, title: String, depth: Int, ordinalPath: String,
                                       lastSibling: Boolean, openHistory: (() -> Unit)? = null,
                                       item: ConversationItem? = null,
                                       branch: @Composable () -> Unit = {}) {
    val indent = (depth.coerceIn(1,3)*10).dp
    val bg = if (layout != DrawerLayout.Original) Modifier.background(C.colors.canvas) else Modifier
    Column(Modifier.fillMaxWidth().then(bg)) {
        FullHeightGutterRow(
            modifier = Modifier.fillMaxWidth().padding(start = indent, end = 10.dp),
            minHeight = 48.dp,
            spacing = 6.dp,
            gutter = if (layout == DrawerLayout.Ledger) null else ({
                Canvas(Modifier.fillMaxSize()) {
                    val rtl=layoutDirection==LayoutDirection.Rtl
                    val x=if(rtl) size.width-4.dp.toPx() else 4.dp.toPx();val end=if(rtl) 0f else size.width;val y=size.height/2
                    val stroke=if(layout==DrawerLayout.Rail) 2.dp.toPx() else 1.dp.toPx()
                    drawLine(layout.tint,Offset(x,0f),Offset(x,if(lastSibling) y else size.height),stroke)
                    if(layout==DrawerLayout.Rail) {
                        val curve=Path().apply { moveTo(x,0f); lineTo(x,y/2); quadraticTo(x,y,end,y) }
                        drawPath(curve,layout.tint,style=Stroke(stroke));drawCircle(layout.tint,2.dp.toPx(),Offset(end,y))
                    } else drawLine(layout.tint,Offset(x,y),Offset(end,y),stroke)
                }
            }),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (layout == DrawerLayout.Ledger) Text(ordinalPath, style = CType.data, color = layout.tint)
                branch()
                Column(Modifier.weight(1f).then(if(openHistory!=null) Modifier.clickable(role=Role.Button,onClick=openHistory) else Modifier)
                    .heightIn(min=48.dp).padding(vertical=4.dp),verticalArrangement=Arrangement.Center) {
                    DelegateTitle(title, item)
                    Text(androidx.compose.ui.res.stringResource(if(openHistory==null) app.hermesandroid.R.string.delegate_info else app.hermesandroid.R.string.delegate_level,depth),style=CType.footnote,color=C.colors.secondary)
                }
            }
        }
        HorizontalDivider(color=C.colors.hairline)
    }
}
