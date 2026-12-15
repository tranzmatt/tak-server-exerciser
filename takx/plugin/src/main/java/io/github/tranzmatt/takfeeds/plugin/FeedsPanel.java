package io.github.tranzmatt.takfeeds.plugin;

import java.awt.BorderLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;

/** The tak-feeds control panel. Skeleton in Task 1; filled in by Task 8. */
final class FeedsPanel extends JPanel {
    private static final long serialVersionUID = 1L;

    FeedsPanel() {
        super(new BorderLayout());
        add(new JLabel("tak-feeds loaded", SwingConstants.CENTER), BorderLayout.CENTER);
    }
}
