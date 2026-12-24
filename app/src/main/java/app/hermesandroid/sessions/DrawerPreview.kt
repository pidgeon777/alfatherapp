package app.hermesandroid.sessions

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.hermesandroid.R
import app.hermesandroid.ui.theme.C
import java.util.Locale

@Composable internal fun ConversationMiniature(view: ConversationView, modifier: Modifier) {
    val label = stringResource(R.string.drawer_preview,stringResource(view.title))
    Canvas(modifier.semantics { contentDescription=label }) {
        val mint = Color(0xff8be3c8); val ink = Color(0xffe9eaec); val muted = Color(0xff727680)
        fun bar(x:Int,y:Int,w:Int,h:Int,c:Color) = drawRect(c,Offset(x*size.width/66,y*size.height/62),Size(w*size.width/66,h*size.height/62))
        drawRect(Color(0xff0f0f10)); bar(4,3,18,3,ink); bar(55,3,6,3,mint)
        val x = if (view==ConversationView.Register) 14 else 4
        if (x==14) repeat(4) { bar(3,10+it*10,6,6,muted) }
        val start = when (view) {
            ConversationView.Compact,ConversationView.Quick -> { repeat(4) { bar(4+15*it,9,12,6,muted) }; 19 }
            ConversationView.Avatar -> { repeat(4) { bar(4+30*(it%2),9+7*(it/2),27,5,muted) }; 25 }
            ConversationView.Lane -> { bar(4,10,57,9,Color(0xff24443f)); bar(8,13,25,2,mint); 22 }
            else -> 11
        }
        val step = if (view==ConversationView.Compact || view==ConversationView.Detail) 9 else 13
        for (y in start..46 step step) {
            val left = when(view) {
                ConversationView.Avatar, ConversationView.Groups -> { bar(4,y,5,5,mint); 12 }
                ConversationView.Lane -> { bar(4,y,13,2,muted); 20 }
                else -> x
            }
            bar(left,y,21,2,ink); bar(left,y+4,15,1,muted); bar(48,y,10,2,mint)
            when(view) {
                ConversationView.Register -> repeat(5) { bar(14+it*10,y+7,5,2,mint) }
                ConversationView.Path -> repeat(4) { bar(5+it*11,y+7,8,2,mint) }
                ConversationView.DoubleRow,ConversationView.Quick -> bar(4,y+7,17,2,Color(0xffffcc86))
                ConversationView.Draft -> bar(4,y+7,44,2,Color(0xffffcc86))
                ConversationView.Detail -> bar(60,y+2,2,2,ink)
                else -> Unit
            }
        }
        if (view==ConversationView.DoubleRow || view==ConversationView.Quick) repeat(5) { bar(4+it*13,55,6,4,if(it==2) mint else muted) }
        else if (view!=ConversationView.Register) { bar(4,55,20,4,muted); bar(30,55,31,4,mint) }
    }
}

/** Illustrations only: synthetic input, never a peek at the current user's sessions or history. */
private val samples = listOf(
    SessionRow("atlas","Atlas", "Lunar atlas",200.0,"chat",true,messageCount=12,model="Orion",lastActivity=200.0),
    SessionRow("color","Chromia", "Palette",190.0,"chat",false,messageCount=8,model="Nova",lastActivity=190.0),
    SessionRow("map","Aria", "Map",180.0,"chat",false,messageCount=5,model="Orion",lastActivity=180.0),
    SessionRow("delta","Delta", "Wave",170.0,"chat",false,messageCount=3,model="Nova",lastActivity=170.0),
)
@Composable internal fun DrawerPreview(a: DrawerAppearance, modifier: Modifier=Modifier) {
    val layout=a.layout; val ink=C.colors.text; val muted=Color(0xffabb1b8); val tint=layout.tint
    val bg=when(layout) { DrawerLayout.Rail->Color(0xff111a1b); DrawerLayout.Radar->Color(0xff14181e)
        DrawerLayout.Ledger->Color(0xff17191b); DrawerLayout.Lens->Color(0xff19171d); DrawerLayout.Accordion->Color(0xff1a1818); else->Color(0xff141517) }
    val groups=remember(layout) { drawerBands(samples,layout,0L,false,layout.searchFirst,Locale.ROOT) }
    val previewLabel=stringResource(R.string.drawer_preview,stringResource(layout.label))
    val pin=stringResource(R.string.chatsscreen_pinned); val recent=stringResource(R.string.drawer_recent)
    val hits=stringResource(R.string.chatsscreen_in_messages);val titles=stringResource(R.string.drawer_titles)
    val nav=listOf(stringResource(R.string.chatsscreen_tasks),stringResource(R.string.drawer_bots),stringResource(R.string.chatsscreen_projects),stringResource(R.string.chatsscreen_artifacts))
    val settings=stringResource(R.string.chatsscreen_settings); val new=stringResource(R.string.chatsscreen_new_chat)
    val paint=remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { typeface=android.graphics.Typeface.DEFAULT } }
    Canvas(modifier.semantics { contentDescription=previewLabel }) {
        fun rect(x:Float,y:Float,w:Float,h:Float,color:Color) = drawRect(color,Offset(x,y),Size(w,h))
        fun line(x:Float,y:Float,x2:Float,y2:Float,color:Color) = drawLine(color,Offset(x,y),Offset(x2,y2),1.25f)
        fun text(str:String,x:Float,y:Float,h:Float=11f,color:Color=ink) {
            paint.textSize=h; paint.color=android.graphics.Color.argb(255,(color.red*255).toInt(),(color.green*255).toInt(),(color.blue*255).toInt())
            drawContext.canvas.nativeCanvas.drawText(str,x,y,paint)
        }
        withTransform({scale(size.width/180f,size.height/170f,Offset.Zero)}) {
            rect(0f,0f,180f,170f,bg); text("AllFather",6f,13f,12f);text("⌕",158f,13f,14f,tint)
            if(layout == DrawerLayout.Original) {
                (listOf(new)+nav).forEachIndexed { i,title->text("›  $title",6f,28f+12*i,10f,muted) }
                text(pin,6f,93f,9f); text("◦  Atlas",8f,107f);text(recent,6f,122f,9f);text("◦  Chromia",8f,136f)
            } else {
                nav.forEachIndexed { i,title->text(title,4f+44*i,26f,8f,muted) };line(0f,31f,180f,31f,muted)
                if(layout.searchFirst) {
                    rect(5f,35f,168f,18f,tint.copy(alpha=.13f)); text("⌕  Atlas",8f,47f,11f,tint)
                    text(titles,6f,64f,8f,muted);text("Atlas",8f,78f);text(hits,6f,92f,8f,muted)
                    text("Chromia",8f,106f);text("… Atlas …",8f,118f,10f,tint)
                    if(layout==DrawerLayout.Lens) {rect(6f,124f,166f,22f,tint.copy(alpha=.12f));text("↳  Atlas · 2",12f,139f,11f,tint)}
                    else repeat(2) { row-> repeat(9) { col->rect(6f+19*col,125f+10*row,16f,7f,muted.copy(alpha=.5f)) } }
                } else {
                    var y=35f
                    groups.forEach { group ->
                        text(when(group.band){ Band.Pinned->pin;Band.Recent->recent; Band.Alpha->"A–Z";Band.Tree->"↳";Band.Timeline->"◷";Band.Ledger->"#";else->recent },6f,y+8,8f,tint);y+=12
                        for(entry in group.entries) {
                            if(y>137) break
                            val r=entry.row;val h=if(a.modelPhase || a.activityCount) 24f else 17f
                            if(layout==DrawerLayout.Ledger && entry.number%2==0)rect(0f,y,180f,h,muted.copy(alpha=.15f))
                            when(layout) {
                                DrawerLayout.Index->text(entry.initial,5f,y+11,12f,tint)
                                DrawerLayout.Rail,DrawerLayout.Activity->{line(9f,y,9f,y+h,tint);drawCircle(tint,2.6f,Offset(9f,y+8))}
                                DrawerLayout.Ledger->text("${entry.number}",4f,y+11,10f,tint)
                                DrawerLayout.Tree->text(if(entry.number==1) "⌄" else "·",5f,y+11,12f,tint)
                                else->Unit
                            }
                            text(r.title,21f,y+11);if(a.modelPhase)text(r.model.orEmpty(),22f,y+21,8f,muted)
                            if(a.activityCount)text("09:40 · ${r.messageCount}",116f,y+20,8f,muted)
                            if(layout==DrawerLayout.Radar) {line(98f,y,98f,y+h,muted);line(132f,y,132f,y+h,muted);text(if(entry.number==1) "◆" else "○",106f,y+11,9f,tint);text("◷",140f,y+11,11f,tint)}
                            if(layout==DrawerLayout.Accordion)text("⌄",158f,y+11,11f,tint)
                            y+=h
                            if(entry.number==1 && layout in listOf(DrawerLayout.Tree,DrawerLayout.Rail)) {
                                line(10f,y,10f,y+9,tint);line(10f,y+9,21f,y+9,tint);text("Luna",26f,y+12,10f);y+=16
                            }
                            if(entry.number==2 && layout==DrawerLayout.Accordion) {rect(7f,y,165f,15f,tint.copy(alpha=.16f));text("Palette",15f,y+11,9f);y+=16}
                        }
                    }
                }
            }
            rect(0f,149f,180f,21f,bg);line(0f,150f,180f,150f,muted);drawCircle(muted,5f,Offset(9f,160f));text(settings,18f,164f,9f)
            if(layout!=DrawerLayout.Original){rect(100f,154f,74f,13f,tint);text("+ $new",104f,164f,9f,bg)}
        }
    }
}
