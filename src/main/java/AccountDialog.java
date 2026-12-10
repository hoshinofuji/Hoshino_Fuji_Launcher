import javafx.application.HostServices;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

final class AccountDialog {
    private final Accounts accounts;
    private final HostServices browser;
    private final Consumer<MicrosoftAuth.Profile> selected;
    private final Consumer<String> report;
    private final Dialog<Void> dialog = new Dialog<>();
    private final ListView<MicrosoftAuth.Profile> list = new ListView<>();
    private final Label status = new Label();
    private final Button local = new Button("使用本地玩家");
    private final Button use = new Button("使用所选账户");
    private final Button remove = new Button("移除所选账户");
    private final Button add = new Button("微软登录");
    private boolean busy;

    AccountDialog(Window owner, HostServices browser, Accounts accounts,
                  MicrosoftAuth.Profile active, Consumer<MicrosoftAuth.Profile> selected, Consumer<String> report) {
        this.accounts = accounts;
        this.browser = browser;
        this.selected = selected;
        this.report = report;
        dialog.initOwner(owner);
        dialog.setTitle("游戏账户");
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.setOnCloseRequest(event -> { if (busy) event.consume(); });
        list.setPrefHeight(135);
        list.setCellFactory(items -> new ListCell<>() {
            @Override protected void updateItem(MicrosoftAuth.Profile profile, boolean empty) {
                super.updateItem(profile, empty);
                setText(empty || profile == null ? null : profile.name());
            }
        });
        list.setPlaceholder(new Label("尚未保存微软账户"));
        list.getSelectionModel().selectedItemProperty().addListener((obs, old, newValue) -> updateButtons());
        local.setOnAction(event -> select(null));
        use.setOnAction(event -> select(list.getSelectionModel().getSelectedItem()));
        remove.setOnAction(event -> removeSelected());
        add.setOnAction(event -> signIn());
        status.setWrapText(true);
        var content = new VBox(10, list, new HBox(8, add, use, remove, local), status);
        content.setPadding(new Insets(8));
        dialog.getDialogPane().setContent(content);
        refreshList(active);
        dialog.show();
    }

    private void select(MicrosoftAuth.Profile profile) {
        try {
            accounts.store.select(profile == null ? "" : profile.id());
            selected.accept(profile);
            dialog.close();
        } catch (IOException failure) {
            showError(failure);
        }
    }

    private void refreshList(MicrosoftAuth.Profile profile) {
        try {
            list.getItems().setAll(accounts.store.profiles());
            list.getItems().stream().filter(item -> profile != null && item.id().equals(profile.id()))
                    .findFirst().ifPresent(list.getSelectionModel()::select);
        } catch (IOException failure) {
            showError(failure);
        }
        updateButtons();
    }

    private void updateButtons() {
        boolean empty = list.getSelectionModel().isEmpty();
        list.setDisable(busy);
        local.setDisable(busy);
        add.setDisable(busy);
        use.setDisable(busy || empty);
        remove.setDisable(busy || empty);
        dialog.getDialogPane().lookupButton(ButtonType.CLOSE).setDisable(busy);
    }

    private void removeSelected() {
        var profile = list.getSelectionModel().getSelectedItem();
        if (profile == null) return;
        boolean active = profile.id().equals(accounts.store.selected());
        perform(() -> {
            accounts.remove(profile);
            return profile;
        }, removed -> {
            if (active) selected.accept(null);
            status.setText("已移除账户");
            refreshList(null);
        });
    }

    private void signIn() {
        Window owner = dialog.getDialogPane().getScene().getWindow();
        var prompt = new Dialog<Void>();
        prompt.initOwner(owner);
        prompt.setTitle("微软登录");
        prompt.getDialogPane().getButtonTypes().add(ButtonType.CANCEL);
        var instructions = new Label("正在申请设备代码…");
        var code = new Label();
        code.setStyle("-fx-font-size: 22px; -fx-font-weight: bold;");
        var open = new Button("打开微软登录页");
        var copy = new Button("复制验证码");
        open.setDisable(true);
        copy.setDisable(true);
        var content = new VBox(10, instructions, code, new HBox(8, open, copy));
        content.setPadding(new Insets(8));
        prompt.getDialogPane().setContent(content);

        // Keep the device window open until the profile and credential are saved.
        var finishing = new java.util.concurrent.atomic.AtomicBoolean();
        var task = new Task<MicrosoftAuth.Profile>() {
            @Override protected MicrosoftAuth.Profile call() throws Exception {
                var device = accounts.auth.begin();
                Platform.runLater(() -> {
                    if (!prompt.isShowing() || isCancelled()) return;
                    instructions.setText("在微软页面输入以下验证码，然后返回启动器。");
                    code.setText(device.userCode());
                    open.setOnAction(event -> browser.showDocument(device.verification().toASCIIString()));
                    copy.setOnAction(event -> {
                        var text = new ClipboardContent();
                        text.putString(device.userCode());
                        Clipboard.getSystemClipboard().setContent(text);
                    });
                    open.setDisable(false);
                    copy.setDisable(false);
                });
                var session = accounts.auth.complete(device, message -> {
                    finishing.set(true);
                    updateMessage(message);
                });
                updateMessage("正在保存账户。若 macOS 要求访问钥匙串，请允许。");
                accounts.save(session);
                return session.profile();
            }
        };
        task.messageProperty().addListener((observable, before, after) -> {
            instructions.setText(after);
            code.setText("");
            open.setDisable(true);
            copy.setDisable(true);
            prompt.getDialogPane().lookupButton(ButtonType.CANCEL).setDisable(true);
        });
        prompt.setOnCloseRequest(event -> {
            if (finishing.get() && !task.isDone()) event.consume();
        });
        prompt.setOnHidden(event -> {
            if (task.cancel()) {
                status.setText("登录已取消。请重新申请验证码后完成授权。");
                report.accept(status.getText());
            }
        });
        task.setOnFailed(event -> {
            prompt.close();
            showError(task.getException());
        });
        task.setOnSucceeded(event -> {
            prompt.close();
            var profile = task.getValue();
            refreshList(profile);
            select(profile);
            if (!dialog.isShowing()) report.accept("已登录 Minecraft：" + profile.name());
        });
        prompt.show();
        start(task);
    }

    private <T> void perform(Callable<T> operation, Consumer<T> completed) {
        busy = true;
        updateButtons();
        status.setText("正在更新账户…");
        var task = new Task<T>() {
            @Override protected T call() throws Exception { return operation.call(); }
        };
        task.setOnSucceeded(event -> {
            busy = false;
            updateButtons();
            completed.accept(task.getValue());
        });
        task.setOnFailed(event -> {
            busy = false;
            updateButtons();
            showError(task.getException());
        });
        start(task);
    }

    private void showError(Throwable failure) {
        String message = failure instanceof IOException
                ? Objects.requireNonNullElse(failure.getMessage(), "账户操作失败") : "账户操作失败";
        status.setText(message);
        report.accept(message);
    }

    private static void start(Task<?> task) {
        Thread.ofPlatform().daemon().name("launcher-account").start(task);
    }
}
