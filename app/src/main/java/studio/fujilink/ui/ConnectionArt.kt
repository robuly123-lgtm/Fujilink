package studio.fujilink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import kotlin.math.*

/** Original vector illustration, rendered at device density. No image or USB data is fabricated. */
@Composable internal fun ConnectionArt(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val factor = min(size.width / 338f, size.height / 172f)
        translate((size.width - 338f * factor) / 2, (size.height - 172f * factor) / 2) {
            scale(factor, factor, Offset.Zero) {
                val steel = Color(0xffa7abad)
                val metal = Brush.verticalGradient(listOf(Color(0xfff2f3ef), Color(0xffc3c8c8),
                    Color(0xff8b9294), Color(0xffb2b6b5)), 32f, 72f)
                fun rect(x: Float,y: Float,w: Float,h: Float,r: Float,color: Color) =
                    drawRoundRect(color, Offset(x,y), Size(w,h), CornerRadius(r))
                fun line(x: Float,y: Float,u: Float,v: Float,c: Color,w: Float = 1f) =
                    drawLine(c, Offset(x,y), Offset(u,v), w, StrokeCap.Round)
                val graphite = Color(0xff272a2b)
                val black = Color(0xff080a0b)
                fun dial(x: Float, y: Float, w: Float, h: Float) {
                    rect(x, y, w, h, 2f, Color(0xff8f9596))
                    rect(x+.4f,y+1,w-.8f,h-2,1f,Color(0xff454849))
                    for (i in 1 until w.toInt() step 2) line(x+i,y+2,x+i,y+h-2,steel,.62f)
                    line(x+2, y+.8f, x+w-2,y+.8f,Color(0xffdfe4e3),.85f)
                }
                fun ring(c: Offset, r: Float, color: Color, width: Float = 1f) =
                    drawCircle(color,r,c,style = Stroke(width))
                // Soft cable jacket with highlights and two USB-C strain reliefs.
                val cable = Path().apply {
                    moveTo(187f, 91f)
                    lineTo(202f,91f)
                    cubicTo(228f,91f,204f,151f,237f,151f)
                    lineTo(254f,151f)
                    cubicTo(269f,151f,270f,145f,270f,131f)
                }
                drawPath(cable,black,style=Stroke(6.5f, cap = StrokeCap.Round))
                drawPath(cable,Color(0xff269565),style=Stroke(4.4f, cap = StrokeCap.Round))
                translate(top=-.65f) { drawPath(cable,Green,style=Stroke(2.6f,cap=StrokeCap.Round)) }
                rect(177f,86.5f,15f,9f,2f,steel)
                rect(179f,86.5f,15f,9f,2f,Color(0xff495153))
                rect(194f,88f,4f,6f,1f,Color(0xff858d8d))
                rect(265.8f,125f,8.4f,11f,1.5f,Color(0xff899294))
                rect(266.6f,126f,6.8f,9f,1.2f,Color(0xff50565a))
                // Machined top plate, knurled dials, textured grip.
                dial(38f,36f,20f,13f)
                dial(64f,35f,26f,14f)
                dial(142f,35f,26f,14f)
                rect(46f,32f,8f,4.5f,1f,Color(0xffd95d51))
                rect(98f,23f,30f,5f,1.5f,graphite)
                line(100f,23f,126f,23f,steel)
                rect(27f,48f,153f,80f,6.5f,black)
                rect(28f,47f,151f,79f,5.7f,Color(0xff9ba1a0))
                rect(29f,50f,149f,72f,4f,graphite)
                rect(29f,63f,149f,59f,2f,Color(0xff101112))
                val body = Path().apply {
                    moveTo(28f,65f); lineTo(28f,50f); quadraticTo(28f,45f,34f,45f)
                    lineTo(91f,45f); lineTo(98f,29f); quadraticTo(99f,26f,103f,26f)
                    lineTo(124f,26f); quadraticTo(128f,26f,129f,29f); lineTo(136f,45f)
                    lineTo(173f,45f); quadraticTo(179f,45f,179f,51f); lineTo(179f,65f); close()
                }
                drawPath(body,metal)
                drawPath(body,Color(0xffe5e7e5),style=Stroke(.65f))
                rect(93f,46f,41f,16f,3f,Color(0xff333739))
                rect(97f,47f,33f,13f,3f,Color(0xff171a1a))
                // Raised X mark on the prism and strap loops.
                line(110f,33f,116f,40f,graphite,1.6f)
                line(116f,33f,110f,40f,graphite,1.6f)
                ring(Offset(28f,61f),3f,steel,2f)
                ring(Offset(179f,61f),3f,steel,2f)
                rect(34f,54f,19f,6f,2f,graphite)
                for (i in 36..50 step 2) line(i.toFloat(),55f,i.toFloat(),58f,steel,.5f)
                rect(34f,65f,26f,57f,6f,Color(0xff292c2d))
                rect(56f,66f,5f,55f,2f,black.copy(alpha=.5f))
                for (j in 0..17) for (i in 0..46) {
                    val x = 33f + i*3f + (j%2)*1.5f
                    val y = 68f + j*3f
                    if (x < 64f || x > 153f) drawCircle(steel.copy(alpha=.2f),.45f,Offset(x,y))
                }
                drawCircle(black,4.5f,Offset(71f,54f))
                drawCircle(Color(0xff8cafac),1.5f,Offset(70f,53f))
                drawCircle(black,4.3f,Offset(163f,56f))
                drawCircle(Green,1.8f,Offset(163f,56f))
                rect(150f,109f,16f,5f,1.5f,Color(0xff545a5c))
                // Lens barrel, coating, glass and reflection.
                val c = Offset(110f,89f)
                val edge = Brush.sweepGradient(listOf(steel, graphite, Color(0xffb3bab9), black,
                    Color(0xffe6ebe8),graphite,steel),c)
                drawCircle(Color.Black.copy(.5f),44f,c+Offset(-1.4f,3.8f))
                drawCircle(edge,44.3f,c)
                drawCircle(black,42.3f,c)
                for (i in 0..111) {
                    val a = i * 2 * PI / 112
                    val dir = Offset(cos(a).toFloat(), sin(a).toFloat())
                    drawLine(Color(0xff4f5455),c+dir*39.2f,c+dir*41.4f,.8f)
                }
                ring(c,38.2f,Color(0xff666b6a),.65f)
                drawCircle(Color(0xff191c1c),36.8f,c)
                ring(c,34.5f,black,1.5f)
                for (i in 0..22) {
                    val a = (i * 4 - 137) * PI / 180.0
                    val dir = Offset(cos(a).toFloat(), sin(a).toFloat())
                    drawLine(steel.copy(alpha=.78f),c+dir*31.5f,c+dir*(if (i%4==0) 34f else 32.5f),.7f)
                }
                ring(c,28.7f,Color(0xff070909),2f)
                drawCircle(edge,27.7f,c)
                drawCircle(black,26.7f,c)
                drawCircle(Brush.radialGradient(listOf(Color(0xff05080c),Color(0xff0b141a),
                    Color(0xff253b41),Color(0xff10151c)),c+Offset(1f,-2f),25f),25f,c)
                ring(c,21f,Color(0xff527570).copy(.5f),.6f)
                drawCircle(Color(0xff0a1014),16f,c)
                drawCircle(Brush.radialGradient(listOf(Color(0xff376765),black),c+Offset(-5f,-5f),17f),13f,c)
                drawCircle(Color(0xff010406),8.6f,c)
                drawOval(Color(0xff96ffe3).copy(.28f),Offset(100f,75f),Size(10f,6f))
                drawCircle(Color(0xffd0fff6).copy(.82f),2f,c+Offset(-6f,-7f))
                drawCircle(Color(0xff989afb).copy(.6f),1.4f,c+Offset(9f,9f))
                drawArc(Color(0xff7ebbb4).copy(.45f),29f,62f,false,c-Offset(18f,18f),
                    Size(36f,36f),style=Stroke(1.1f))
                drawCircle(Color(0xffff7655),1.3f,c+Offset(0f,38f))
                // Handset with viewfinder and upload symbol.
                rect(238f,19f,64f,111f,11f,black)
                rect(237f,18f,64f,111f,11f,Color(0xff919799))
                rect(238.5f,19.5f,61f,108f,10f,black)
                rect(300f,45f,2f,12f,.7f,steel)
                rect(236f,47f,2f,20f,.8f,steel)
                drawRoundRect(Brush.linearGradient(listOf(Color(0xff243933),Color(0xff0c1614)),
                    Offset(242f,22f),Offset(293f,120f)),Offset(241f,22f),Size(56f,103f),CornerRadius(8f))
                drawCircle(black,2f,Offset(269f,26f))
                line(259f,120.5f,279f,120.5f,Color(0xffc0ceca),1.6f)
                for (x in listOf(-1,1)) for (y in listOf(-1,1)) {
                    val p = Offset(269f+x*18,73f+y*18)
                    drawLine(Green.copy(.62f),p,p-Offset(x*6f,0f),1.3f)
                    drawLine(Green.copy(.62f),p,p-Offset(0f,y*6f),1.3f)
                }
                val focus = Offset(269f,73f)
                for (i in 0..5) rotate(i*60f, focus) {
                    val blade = Path().apply {
                        moveTo(267.3f,68.1f)
                        lineTo(278.95f,68.1f)
                        quadraticTo(276.6f,62.8f,271f,62.25f)
                        close()
                    }
                    drawPath(blade,Green)
                }
            }
        }
    }
}
