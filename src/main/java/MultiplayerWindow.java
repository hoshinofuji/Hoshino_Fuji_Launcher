import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class MultiplayerWindow {
    private final Terracotta network = new Terracotta();
    private final Stage window = new Stage();
    private final Supplier<String> player;
    private final TextField room = new TextField();
    private final TextField result = new TextField();
    private final Label status = new Label("正在准备陶瓦联机组件…");
    private final Button host = new Button("创建房间");
    private final Button join = new Button("加入房间");
    private final Button leave = new Button("结束联机");
    private final Button copy = new Button("复制");
    private final Button retry = new Button("重新配置");
    private final Timeline refresh;
    private Path executable;
    private boolean active;
    private boolean pending;

    MultiplayerWindow(Stage owner, Supplier<String> player, Consumer<String> browser) {
        this.player = player;
        window.initOwner(owner);
        window.setTitle("多人联机");
        Label credit = new Label("Terracotta（陶瓦联机） © burningtnt 及贡献者 · AGPL-3.0-or-later");
        var upstream = new Hyperlink("陶瓦联机项目");
        upstream.setOnAction(event -> browser.accept(Terracotta.DOWNLOAD));
        retry.setOnAction(event -> prepare());
        retry.setVisible(false);
        retry.managedProperty().bind(retry.visibleProperty());
        room.setPromptText("U/XXXX-XXXX-XXXX-XXXX");
        room.textProperty().addListener((property, oldValue, newValue) -> updateButtons());
        result.setEditable(false);
        result.setPromptText("房间号或游戏连接地址");
        result.setPrefColumnCount(25);
        result.textProperty().addListener((property, oldValue, newValue) -> updateButtons());
        host.setOnAction(event -> start(null));
        join.setOnAction(event -> {
            try {
                start(Terracotta.roomCode(room.getText()));
            } catch (IllegalArgumentException invalid) {
                status.setText(invalid.getMessage());
            }
        });
        leave.setOnAction(event -> perform(() -> { network.leave(); return null; }, ignored -> {
            active = false;
            result.clear();
            status.setText("已结束联机");
        }));
        copy.setOnAction(event -> {
            var clipboard = new ClipboardContent();
            clipboard.putString(result.getText());
            Clipboard.getSystemClipboard().setContent(clipboard);
        });
        status.setWrapText(true);
        VBox layout = new VBox(13, credit, new HBox(8, upstream, retry),
                new Label("房主在游戏中对局域网开放存档，好友可用房间号加入。"),
                room, new HBox(8, host, join, leave), new HBox(8, result, copy), status);
        layout.setPadding(new Insets(18));
        var scene = new Scene(layout, 560, 305);
        scene.getStylesheets().addAll(owner.getScene().getStylesheets());
        window.setScene(scene);
        refresh = new Timeline(new KeyFrame(Duration.seconds(1), event -> {
            if (active && !pending) perform(network::state, this::showState);
        }));
        refresh.setCycleCount(Timeline.INDEFINITE);
        window.setOnShown(event -> {
            refresh.play();
            if (executable == null && !pending) prepare();
        });
        window.setOnHidden(event -> refresh.stop());
        updateButtons();
    }

    void show() {
        window.show();
        window.toFront();
    }

    void shutdown() {
        try {
            network.leave();
        } catch (IOException ignored) {
            // The component may already have stopped.
        }
    }

    private void prepare() {
        retry.setVisible(false);
        status.setText("正在准备陶瓦联机组件…");
        perform(() -> TerracottaInstaller.prepare(message ->
                javafx.application.Platform.runLater(() -> status.setText(message))), binary -> {
            executable = binary;
            status.setText("陶瓦组件已就绪，可以创建或加入房间。");
        });
    }

    private void start(String invitation) {
        if (executable == null) return;
        Path binary = executable;
        String name = player.get();
        status.setText("正在启动陶瓦联机…");
        result.clear();
        perform(() -> {
            network.start(binary, name.matches("[A-Za-z0-9_]{1,16}") ? name : "Player", invitation);
            return null;
        }, ignored -> {
            active = true;
            status.setText(invitation == null ? "请在游戏内对局域网开放世界。" : "正在连接房间…");
        });
    }

    private void showState(Terracotta.State state) {
        switch (state.phase()) {
            case "host-scanning" -> status.setText("等待局域网世界。请在游戏暂停菜单中选择「对局域网开放」。");
            case "host-starting" -> status.setText("已发现局域网世界，正在创建房间…");
            case "host-ok" -> {
                result.setText(state.room());
                status.setText("房间已创建。复制房间号发给好友。");
            }
            case "guest-connecting", "guest-starting" -> status.setText("正在连接房间…");
            case "guest-ok" -> {
                result.setText(state.address());
                status.setText("房间已连接。在 Minecraft 的「多人游戏 → 直接连接」中粘贴上方地址。");
            }
            case "exception" -> {
                result.clear();
                status.setText("陶瓦联机失败（错误 " + state.error() + "）。请结束联机后重试。");
            }
            case "waiting" -> {
                result.clear();
                status.setText("房间已结束。");
                active = false;
                perform(() -> { network.leave(); return null; }, ignored -> {});
            }
            default -> status.setText("正在等待陶瓦组件…");
        }
    }

    private <T> void perform(Callable<T> work, Consumer<T> done) {
        pending = true;
        updateButtons();
        var task = new Task<T>() {
            @Override protected T call() throws Exception { return work.call(); }
        };
        task.setOnSucceeded(event -> {
            pending = false;
            done.accept(task.getValue());
            updateButtons();
        });
        task.setOnFailed(event -> {
            pending = false;
            result.clear();
            Throwable failure = task.getException();
            status.setText(failure instanceof IOException ? failure.getMessage() : "陶瓦联机操作失败");
            if (executable == null) retry.setVisible(true);
            updateButtons();
        });
        Thread.ofVirtual().start(task);
    }

    private void updateButtons() {
        host.setDisable(executable == null || active || pending);
        join.setDisable(host.isDisabled() || room.getText().isBlank());
        retry.setDisable(pending);
        copy.setDisable(result.getText().isBlank());
        leave.setDisable(!active || pending);
        room.setDisable(active || pending);
    }
}
