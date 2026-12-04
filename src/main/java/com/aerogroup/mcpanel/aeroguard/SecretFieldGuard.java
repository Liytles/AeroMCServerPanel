package com.aerogroup.mcpanel.aeroguard;

import javafx.scene.control.PasswordField;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.DragEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import java.util.Objects;

public final class SecretFieldGuard {
    private static final Object GUARD_KEY = new Object();

    private SecretFieldGuard() { }

    public static void protect(PasswordField field) {
        Objects.requireNonNull(field, "Korunacak parola alanı boş olamaz.");
        if (field.getProperties().putIfAbsent(GUARD_KEY, Boolean.TRUE) != null) {
            return;
        }

        field.setContextMenu(null);
        field.contextMenuProperty().addListener((obs, oldMenu, newMenu) -> {
            if (newMenu != null) {
                field.setContextMenu(null);
            }
        });

        field.addEventFilter(ContextMenuEvent.CONTEXT_MENU_REQUESTED, ContextMenuEvent::consume);

        field.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            KeyCode code = event.getCode();
            if (code == KeyCode.COPY || code == KeyCode.CUT) {
                event.consume();
                return;
            }
            if (event.isShortcutDown() && (code == KeyCode.C || code == KeyCode.X || code == KeyCode.INSERT)) {
                event.consume();
                return;
            }
            if (event.isShiftDown() && code == KeyCode.DELETE) {
                event.consume();
            }
        });

        field.addEventFilter(KeyEvent.KEY_TYPED, event -> {
            String ch = event.getCharacter();
            if ("\u0003".equals(ch) || "\u0018".equals(ch)) {
                event.consume();
            }
        });

        field.addEventFilter(MouseEvent.DRAG_DETECTED, MouseEvent::consume);
        field.addEventFilter(DragEvent.ANY, event -> {
            if (event.getGestureSource() == field) {
                event.consume();
            }
        });

        field.focusedProperty().addListener((obs, wasFocused, isFocused) -> {
            if (!isFocused) {
                field.deselect();
            }
        });
    }

    public static void clear(PasswordField field) {
        if (field == null) {
            return;
        }
        field.deselect();
        field.clear();
    }
}
