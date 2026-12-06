package com.orbita.ide;
import android.graphics.*;
import android.graphics.drawable.Drawable;

/** Small vector glyphs from the HTML design, drawn directly by Android Canvas. */
public final class OrbitGlyph extends Drawable {
 final Paint p=new Paint(3);final String name;final int color,size;int alpha=255;
 public OrbitGlyph(String n,int c){this(n,c,24);}
 public OrbitGlyph(String n,int c,int pixels){name=n;color=c;size=pixels;}
 void line(Canvas c,float... xy){Path path=new Path();path.moveTo(xy[0],xy[1]);for(int i=2;i<xy.length;i+=2)path.lineTo(xy[i],xy[i+1]);c.drawPath(path,p);}
 void rect(Canvas c,float l,float t,float r,float b,float radius){c.drawRoundRect(l,t,r,b,radius,radius,p);}
 public void draw(Canvas canvas){int saved=canvas.save();Rect b=getBounds();float s=Math.min(b.width(),b.height())/24f;canvas.translate(b.left+(b.width()-24*s)/2,b.top+(b.height()-24*s)/2);canvas.scale(s,s);p.setColor(color);p.setAlpha(Color.alpha(color)*alpha/255);p.setStrokeWidth(1.5f);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);p.setStyle(Paint.Style.STROKE);
  switch(name){
   case "orbit":canvas.drawCircle(12,12,8,p);canvas.save();canvas.rotate(-28,12,12);canvas.drawOval(1,8,23,16,p);canvas.restore();line(canvas,5,20,19,4);break;
   case "next_chevron":line(canvas,9,5,16,12,9,19);break;
   case "cookie":
    canvas.drawArc(3,3,21,21,3,272,false,p);
    line(canvas,13,3,14,7,17,9,21,12);
    p.setStyle(Paint.Style.FILL);
    canvas.drawCircle(8,10,1,p);
    canvas.drawCircle(12,15,1,p);
    canvas.drawCircle(7,15,1,p);
    break;
   case "back":line(canvas,14,5,7,12,14,19);break;
   case "up":line(canvas,6,14,12,8,18,14);break;
   case "down":line(canvas,6,10,12,16,18,10);break;
   case "settings":canvas.drawCircle(12,12,3,p);for(int i=0;i<8;i++){double a=i*Math.PI/4;line(canvas,12+(float)Math.cos(a)*7,12+(float)Math.sin(a)*7,12+(float)Math.cos(a)*9,12+(float)Math.sin(a)*9);}canvas.drawCircle(12,12,7,p);break;
   case "sliders":line(canvas,3,7,11,7);line(canvas,17,7,21,7);line(canvas,3,17,7,17);line(canvas,13,17,21,17);canvas.drawCircle(14,7,2,p);canvas.drawCircle(10,17,2,p);break;
   case "grid":p.setStyle(Paint.Style.FILL);for(int x=0;x<2;x++)for(int y=0;y<2;y++)rect(canvas,5+x*8,5+y*8,10+x*8,10+y*8,1);break;
   case "play":p.setStyle(Paint.Style.FILL);Path play=new Path();play.moveTo(9,5);play.lineTo(20,12);play.lineTo(9,19);play.close();canvas.drawPath(play,p);break;
   case "pause":p.setStrokeWidth(3);line(canvas,8,6,8,18);line(canvas,16,6,16,18);break;
   case "prev":line(canvas,6,6,6,18);line(canvas,18,6,9,12,18,18,18,6);break;
   case "next":line(canvas,18,6,18,18);line(canvas,6,6,15,12,6,18,6,6);break;
   case "moon":p.setStyle(Paint.Style.FILL);Path moon=new Path();moon.addCircle(12,12,7,Path.Direction.CW);Path cut=new Path();cut.addCircle(9,9,7,Path.Direction.CW);moon.op(cut,Path.Op.DIFFERENCE);canvas.drawPath(moon,p);break;
   case "close":line(canvas,6,6,18,18);line(canvas,18,6,6,18);break;
   case "bell":Path bell=new Path();bell.moveTo(5,17);bell.cubicTo(7,15,6,13,6,10);bell.cubicTo(6,2,18,2,18,10);bell.cubicTo(18,13,17,15,19,17);bell.close();canvas.drawPath(bell,p);line(canvas,10,21,14,21);line(canvas,12,2,12,3);break;
   case "search":canvas.drawCircle(10.5f,10.5f,6.5f,p);line(canvas,16,16,21,21);break;
   case "arrow":line(canvas,4,12,20,12);line(canvas,15,7,20,12,15,17);break;
   case "camera":line(canvas,3,7,7,7,9,4,15,4,17,7,21,7,21,20,3,20,3,7);canvas.drawCircle(12,13,4,p);break;
   case "instagram":rect(canvas,3,3,21,21,5);canvas.drawCircle(12,12,4,p);p.setStyle(Paint.Style.FILL);canvas.drawCircle(17.5f,6.5f,.8f,p);break;
   case "photos":canvas.save();canvas.rotate(45,12,12);canvas.drawRect(7,3,17,21,p);canvas.drawRect(3,7,21,17,p);canvas.restore();p.setStyle(Paint.Style.FILL);canvas.drawCircle(12,12,3,p);break;
   case "youtube":p.setStyle(Paint.Style.FILL);rect(canvas,2,5,22,19,5);p.setColor(0xff111017);Path triangle=new Path();triangle.moveTo(10,9);triangle.lineTo(16,12);triangle.lineTo(10,15);triangle.close();canvas.drawPath(triangle,p);break;
   case "whatsapp":Path chat=new Path();chat.moveTo(20.7f,12);chat.cubicTo(20.7f,18.5f,13.5f,23,8,20);chat.lineTo(2,22);chat.lineTo(4,16);chat.cubicTo(0,7,8,0,16,3);chat.cubicTo(19.5f,4.5f,21.5f,8,20.7f,12);canvas.drawPath(chat,p);line(canvas,8,7,10,10,9,11,13,15,14,14,17,16);break;
   case "speaker":case "speaker-high":
    line(canvas,4,9,8,9,13,5,13,19,8,15,4,15,4,9);
    if(name.equals("speaker-high")){canvas.drawArc(11,5,22,19,-55,110,false,p);canvas.drawArc(12,8,18,16,-55,110,false,p);}
    break;
   case "lyrics":line(canvas,4,6,20,6);line(canvas,4,12,16,12);line(canvas,4,18,12,18);break;
   case "output":rect(canvas,3,3,21,16,3);line(canvas,8,22,12,17,16,22,8,22);break;
   case "music":line(canvas,9,17,9,5,19,3,19,15);canvas.drawOval(4,15,9,20,p);canvas.drawOval(14,13,19,18,p);line(canvas,9,8,19,6);break;
   case "notes":rect(canvas,4,3,20,21,3);line(canvas,8,8,16,8);line(canvas,8,12,16,12);line(canvas,8,16,13,16);break;
   case "calendar":rect(canvas,3,5,21,21,3);line(canvas,7,2,7,7);line(canvas,17,2,17,7);line(canvas,3,10,21,10);line(canvas,8,14,9,14);line(canvas,14,14,15,14);break;
   case "contacts":canvas.drawCircle(12,8,4,p);Path person=new Path();person.moveTo(4,21);person.cubicTo(4,12,20,12,20,21);person.close();canvas.drawPath(person,p);break;
   case "clock":canvas.drawCircle(12,12,9,p);line(canvas,12,6,12,12,16,14);break;
   case "calc":rect(canvas,5,2,19,22,3);line(canvas,8,6,16,6);for(int y=11;y<20;y+=4){line(canvas,8,y,9,y);line(canvas,15,y,16,y);}break;
   case "browser":canvas.drawCircle(12,12,9,p);line(canvas,16,8,13.5f,13.5f,8,16,10.5f,10.5f,16,8);break;
   case "phone":line(canvas,7,3,10,8,7,11,13,17,16,14,21,17,19,21,14,20,7,16,3,9,3,5,7,3);break;
   case "message":rect(canvas,3,3,21,19,5);line(canvas,5,19,2,22,3,16);line(canvas,7,9,17,9);line(canvas,7,13,14,13);break;
   case "spark":line(canvas,12,2,15,9,22,12,15,15,12,22,9,15,2,12,9,9,12,2);break;
   case "dot":p.setStyle(Paint.Style.FILL);canvas.drawCircle(12,12,8,p);break;
   case "plan":rect(canvas,4,3,20,21,3);line(canvas,8,8,16,8);line(canvas,8,12,14,12);line(canvas,8,16,11,16);line(canvas,14,16,16,18,19,14);break;
   default:line(canvas,3,7,3,4,10,4,13,7,21,7,21,20,3,20,3,7);line(canvas,3,9,21,9);
  }canvas.restoreToCount(saved);
 }
 public void setAlpha(int a){alpha=a;invalidateSelf();}public void setColorFilter(ColorFilter f){p.setColorFilter(f);invalidateSelf();}public int getOpacity(){return PixelFormat.TRANSLUCENT;}
 public int getIntrinsicWidth(){return size;}public int getIntrinsicHeight(){return size;}
}
