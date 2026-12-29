import java.awt.*; import java.awt.datatransfer.*; import java.awt.dnd.*; import java.awt.event.InputEvent; import java.io.File; import java.util.List; import javax.swing.*;
/** Проверка перетаскивания между программами: окно с файлом и «мышь», которая тянет его в точку x,y. */
public class Drag {
  public static void main(String[] a) throws Exception {
    File f = new File(a[0]); int x = Integer.parseInt(a[1]), y = Integer.parseInt(a[2]);
    JFrame w = new JFrame("src"); JLabel l = new JLabel("FILE", SwingConstants.CENTER); w.add(l);
    w.setAlwaysOnTop(true); w.setBounds(0, 0, 160, 120); w.setVisible(true);
    DragSource.getDefaultDragSource().createDefaultDragGestureRecognizer(l, DnDConstants.ACTION_COPY, e ->
      e.startDrag(null, new Transferable() {
        public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.javaFileListFlavor}; }
        public boolean isDataFlavorSupported(DataFlavor d) { return d.equals(DataFlavor.javaFileListFlavor); }
        public Object getTransferData(DataFlavor d) { return List.of(f); }
      }, new DragSourceAdapter() { public void dragDropEnd(DragSourceDropEvent d) { System.out.println("drop success=" + d.getDropSuccess()); } }));
    Thread.sleep(1500); Robot r = new Robot(); r.setAutoDelay(40);
    r.mouseMove(80, 80); r.mousePress(InputEvent.BUTTON1_DOWN_MASK);
    for (int i = 1; i <= 25; i++) r.mouseMove(80 + (x - 80) * i / 25, 80 + (y - 80) * i / 25);
    Thread.sleep(700);
    javax.imageio.ImageIO.write(r.createScreenCapture(new Rectangle(Toolkit.getDefaultToolkit().getScreenSize())), "png", new File(a[3]));
    r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(1500); System.exit(0);
  }
}
