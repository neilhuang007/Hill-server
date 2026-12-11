import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CompletableFuture;
import javax.swing.*;
import javax.swing.border.Border;
import javax.swing.plaf.basic.BasicButtonUI;
import javax.swing.plaf.basic.BasicProgressBarUI;
import javax.swing.plaf.basic.BasicTextFieldUI;

final class LauncherWindow {
    private static final Color BACKGROUND = new Color(0x171615), TEXT = new Color(0xd0c5c0);
    private static final Color GREEN = new Color(0x86d562), ERROR = new Color(0xffaa96);
    private final Font titleFont = font("Ten", 52), pixelFont = font("Seven", 14), bodyFont = font("Noto", 16);
    private final JFrame frame = new JFrame("Hill Minecraft");
    private final JLabel heading = label("Join the server", titleFont, Color.WHITE);
    private final JLabel destination = label(HillMinecraft.SERVER, bodyFont, TEXT);
    private final JLabel status = label("Checking game files…", bodyFont, TEXT);
    private final JProgressBar progress = new JProgressBar(0, 100);
    private final CardLayout cards = new CardLayout();
    private final JPanel content = new JPanel(cards);
    private final CompletableFuture<String> selection = new CompletableFuture<>();

    LauncherWindow(String fixedName) {
        var page = column();
        page.setBorder(BorderFactory.createEmptyBorder(40, 48, 36, 48));
        page.add(label("Hill: Minecraft Edition · Java " + HillMinecraft.VERSION, pixelFont, GREEN));
        page.add(Box.createVerticalStrut(10));
        page.add(heading);
        page.add(Box.createVerticalStrut(10));
        page.add(destination);
        page.add(Box.createVerticalStrut(26));
        content.setOpaque(false);
        content.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextField username = new JTextField();
        content.add(form(username), "username");
        content.add(loadingPanel(), "loading");
        page.add(content);
        frame.setContentPane(page);
        frame.setIconImage(new ImageIcon(LauncherWindow.class.getResource("/theme/hill.png")).getImage());
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setResizable(false);
        frame.pack();
        frame.setLocationRelativeTo(null);
        if (fixedName != null) start(fixedName);
        frame.setVisible(true);
        if (fixedName == null) username.requestFocusInWindow();
    }

    private JPanel form(JTextField username) {
        var form = column();
        var label = label("Minecraft username", bodyFont, Color.WHITE);
        label.setLabelFor(username);
        form.add(label);
        form.add(Box.createVerticalStrut(7));
        username.setUI(new BasicTextFieldUI());
        username.setFont(bodyFont.deriveFont(18f));
        username.setForeground(Color.WHITE);
        username.setBackground(new Color(0x242321));
        username.setCaretColor(Color.WHITE);
        username.setSelectionColor(GREEN);
        username.setSelectedTextColor(BACKGROUND);
        username.setAlignmentX(Component.LEFT_ALIGNMENT);
        username.setPreferredSize(new Dimension(448, 44));
        username.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        username.setBorder(fieldBorder(TEXT));
        username.addFocusListener(new FocusAdapter() {
            public void focusGained(FocusEvent event) { username.setBorder(fieldBorder(GREEN)); }
            public void focusLost(FocusEvent event) { username.setBorder(fieldBorder(TEXT)); }
        });
        form.add(username);
        form.add(Box.createVerticalStrut(7));
        var hint = label("Use 3 to 16 letters, numbers, or underscores.", bodyFont.deriveFont(14f), TEXT);
        form.add(hint);
        form.add(Box.createVerticalStrut(22));
        var join = new JButton("Join server");
        join.setUI(new BasicButtonUI());
        join.setFont(pixelFont.deriveFont(16f));
        join.setForeground(new Color(0x14210e));
        join.setBackground(GREEN);
        join.setOpaque(true);
        join.setRolloverEnabled(true);
        join.setAlignmentX(Component.LEFT_ALIGNMENT);
        var bevel = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(2, 0, 0, 0, new Color(0xade891)),
                BorderFactory.createMatteBorder(0, 0, 4, 0, new Color(0x4c8e31)));
        join.setBorder(BorderFactory.createCompoundBorder(bevel, BorderFactory.createEmptyBorder(8, 22, 8, 22)));
        join.getModel().addChangeListener(e -> join.setBackground(
                join.getModel().isRollover() ? new Color(0xa0e582) : GREEN));
        join.addActionListener(e -> {
            String name = username.getText();
            if (name.matches("[A-Za-z0-9_]{3,16}")) {
                start(name);
            } else {
                hint.setText("Enter 3 to 16 letters, numbers, or underscores.");
                hint.setForeground(ERROR);
                username.requestFocusInWindow();
            }
        });
        username.addActionListener(e -> join.doClick(0));
        frame.getRootPane().setDefaultButton(join);
        form.add(join);
        return form;
    }

    private JPanel loadingPanel() {
        var loading = column();
        loading.add(status);
        loading.add(Box.createVerticalStrut(12));
        progress.setUI(new BasicProgressBarUI());
        progress.setForeground(GREEN);
        progress.setBackground(new Color(0x373432));
        progress.setBorderPainted(false);
        progress.setAlignmentX(Component.LEFT_ALIGNMENT);
        progress.setMaximumSize(new Dimension(Integer.MAX_VALUE, 8));
        progress.getAccessibleContext().setAccessibleName("Minecraft setup");
        loading.add(progress);
        return loading;
    }

    private void start(String player) {
        heading.setText("Starting game");
        destination.setText(player + " · " + HillMinecraft.SERVER);
        frame.getRootPane().setDefaultButton(null);
        cards.show(content, "loading");
        selection.complete(player);
    }

    String player() throws Exception { return selection.get(); }

    void update(String message, int percent) {
        status.setText(message);
        if (percent >= 0) progress.setValue(percent);
    }

    void close() { frame.dispose(); }

    private static JPanel column() {
        var panel = new JPanel();
        panel.setBackground(BACKGROUND);
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        return panel;
    }

    private static JLabel label(String text, Font font, Color color) {
        var label = new JLabel(text);
        label.setFont(font);
        label.setForeground(color);
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private static Border fieldBorder(Color color) {
        return BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(color, 2),
                BorderFactory.createEmptyBorder(4, 10, 4, 10));
    }

    private static Font font(String name, int size) {
        try (InputStream in = LauncherWindow.class.getResourceAsStream("/theme/" + name + ".font")) {
            if (in == null) throw new IOException("Missing font " + name);
            return Font.createFont(Font.TRUETYPE_FONT, in).deriveFont((float) size);
        } catch (FontFormatException | IOException e) {
            throw new IllegalStateException("Could not open the launcher font " + name, e);
        }
    }
}
