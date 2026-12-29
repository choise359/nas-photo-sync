import java.io.*; import java.util.*;
public class P { public static void main(String[] a) throws Exception {
 File d=new File(System.getProperty("user.home"),"Downloads\\Папка SF"); d.mkdirs();
 for(int i=0;i<30;i++) new File(d,"aa"+i+".txt").createNewFile();
 File c=new File(d,"photo,1 & x.txt"), s=new File(d,"simple file.txt"); c.createNewFile(); s.createNewFile();
 String m=a[0]; File f=m.endsWith("c")?c:s;
 if(m.startsWith("sep")) new ProcessBuilder("explorer.exe","/select,","\""+f+"\"").start();
 if(m.startsWith("cmd")) { var p=new ProcessBuilder("cmd.exe","/c","explorer /select,\"%SF_FILE%\""); p.environment().put("SF_FILE",f.toString()); p.start(); }
 if(m.startsWith("one")) new ProcessBuilder("explorer.exe","/select,"+f).start();
 if(m.startsWith("brw")) { var k=java.awt.Desktop.getDesktop(); System.out.println("supported "+k.isSupported(java.awt.Desktop.Action.BROWSE_FILE_DIR)); if(k.isSupported(java.awt.Desktop.Action.BROWSE_FILE_DIR)) k.browseFileDirectory(f); }
 System.exit(0);
}}
