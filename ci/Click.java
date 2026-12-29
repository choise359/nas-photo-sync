import java.awt.*; import java.awt.event.InputEvent;
public class Click { public static void main(String[] a) throws Exception { Robot r = new Robot(); r.mouseMove(Integer.parseInt(a[0]), Integer.parseInt(a[1])); Thread.sleep(300); r.mousePress(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(80); r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(500); } }
