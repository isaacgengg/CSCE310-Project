package bookstore;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.print.PrinterJob;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.web.WebView;
import javafx.stage.Stage;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/** Screens and widgets shared by the customer and manager apps. */
public final class Ui {
    private Ui() {}

    // ---------- login ----------

    /** Login form. Only accepts accounts with `role`; customers also get a "Create account" link (FR3). */
    static Parent login(String appTitle, String role, Runnable onSuccess) {
        Label title = new Label(appTitle);
        title.setStyle("-fx-font-size: 24px; -fx-font-weight: bold;");
        TextField username = new TextField();
        username.setPromptText("Username");
        PasswordField password = new PasswordField();
        password.setPromptText("Password");
        Button signIn = new Button("Log in");
        signIn.setDefaultButton(true);
        signIn.setMaxWidth(Double.MAX_VALUE);

        signIn.setOnAction(e -> {
            signIn.setDisable(true);
            Api.then(Api.json("POST", Api.USERS + "/login",
                            Map.of("username", username.getText(), "password", password.getText())),
                    res -> {
                        JsonObject s = res.getAsJsonObject();
                        if (!s.get("role").getAsString().equals(role)) {
                            // Wrong app for this account (N5): end that session right away.
                            Api.session = s;
                            Api.send("POST", Api.USERS + "/logout", null);
                            Api.session = null;
                            error("This app is for " + role + "s only.");
                            return;
                        }
                        Api.session = s;
                        password.clear();
                        onSuccess.run();
                    },
                    () -> signIn.setDisable(false));
        });

        VBox box = new VBox(10, title, username, password, signIn);
        if (role.equals("customer")) {
            Hyperlink register = new Hyperlink("Create an account");
            register.setOnAction(e -> register(username, password, signIn));
            box.getChildren().add(register);
        }
        box.setAlignment(Pos.CENTER);
        box.setMaxWidth(300);
        BorderPane root = new BorderPane(box);
        root.setPadding(new Insets(40));
        return root;
    }

    /** Sign-up dialog; on success it fills in the login form and logs straight in. */
    private static void register(TextField loginUser, PasswordField loginPass, Button signIn) {
        TextField username = new TextField();
        PasswordField password = new PasswordField();
        password.setPromptText("At least 8 characters");
        TextField email = new TextField();
        GridPane grid = form("Username", username, "Password", password, "Email", email);

        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Create an account");
        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b ->
                Api.then(Api.json("POST", Api.USERS + "/register", Map.of(
                        "username", username.getText(), "password", password.getText(), "email", email.getText())),
                        res -> {
                            loginUser.setText(username.getText());
                            loginPass.setText(password.getText());
                            signIn.fire();
                        }));
    }

    /** Top bar: who is signed in, plus a Log out button (FR2: the session ends only here). */
    static Node header(String text, Runnable afterLogout) {
        Label who = new Label(text + "  —  signed in as " + Api.session.get("username").getAsString()
                + " (" + Api.session.get("email").getAsString() + ")");
        Button logout = new Button("Log out");
        logout.setOnAction(e -> {
            logout.setDisable(true);
            // Back to the login screen even if the call fails: a session the server already
            // dropped (e.g. after a database reset) or an unreachable server must not trap the user.
            Api.send("POST", Api.USERS + "/logout", null).whenComplete((ok, err) -> Platform.runLater(() -> {
                Api.session = null;
                afterLogout.run();
            }));
        });
        HBox bar = new HBox(10, who, spacer(), logout);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(8, 12, 8, 12));
        bar.setStyle("-fx-background-color: #f0f0f0;");
        return bar;
    }

    // ---------- bill ----------

    /** Opens the bill in its own window with a Print button (FR9: the manager prints it for mailing). */
    static void showBill(int orderId) {
        Api.then(Api.send("GET", Api.ORDERS + "/orders/" + orderId + "/bill", null), html -> {
            WebView web = new WebView();
            web.getEngine().loadContent(html);
            Stage stage = new Stage();
            Button print = new Button("Print...");
            print.setOnAction(e -> {
                PrinterJob job = PrinterJob.createPrinterJob();
                if (job == null) {
                    error("No printer is set up on this computer.");
                } else if (job.showPrintDialog(stage)) {
                    web.getEngine().print(job);
                    job.endJob();
                }
            });
            HBox bar = new HBox(print);
            bar.setPadding(new Insets(8));
            stage.setTitle("Bill for order #" + orderId);
            stage.setScene(new Scene(new BorderPane(web, null, null, bar, null), 760, 640));
            stage.show();
        });
    }

    // ---------- tables ----------

    static <T> TableColumn<JsonObject, T> col(String title, Function<JsonObject, T> value) {
        TableColumn<JsonObject, T> c = new TableColumn<>(title);
        c.setCellValueFactory(cell -> new ReadOnlyObjectWrapper<>(value.apply(cell.getValue())));
        return c;
    }

    /** A number column shown as $0.00 that still sorts numerically. */
    static TableColumn<JsonObject, Double> moneyCol(String title, Function<JsonObject, Double> value) {
        TableColumn<JsonObject, Double> c = col(title, value);
        c.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(Double v, boolean empty) {
                super.updateItem(v, empty);
                setText(empty || v == null ? null : money(v));
                setAlignment(Pos.CENTER_RIGHT);
            }
        });
        return c;
    }

    static TableView<JsonObject> table() {
        TableView<JsonObject> t = new TableView<>();
        t.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        t.setPlaceholder(new Label("Nothing to show"));
        return t;
    }

    /** Order list used by "My Orders", the manager's order screen, and the sales report. */
    static TableView<JsonObject> ordersTable(boolean showCustomer) {
        TableView<JsonObject> t = table();
        t.getColumns().add(col("Order #", o -> num(o, "id").intValue()));
        t.getColumns().add(col("Date", o -> str(o, "created_at")));
        if (showCustomer) {
            t.getColumns().add(col("Customer", o -> str(o, "username")));
            t.getColumns().add(col("Email", o -> str(o, "email")));
        }
        TableColumn<JsonObject, String> items = col("Items", o -> list(o.get("items")).stream()
                .map(i -> str(i, "title") + " ×" + num(i, "qty").intValue())
                .collect(Collectors.joining(", ")));
        items.setPrefWidth(340);
        t.getColumns().add(items);
        t.getColumns().add(moneyCol("Total", o -> num(o, "total")));
        t.getColumns().add(col("Status", o -> str(o, "status")));
        return t;
    }

    // ---------- small helpers ----------

    /** Standard tab layout: optional toolbar, a growing center (usually a table), a button row, optional hint. */
    static Parent pane(Node top, Node center, Node bottom, String hint) {
        VBox box = new VBox(10);
        if (top != null) box.getChildren().add(top);
        VBox.setVgrow(center, Priority.ALWAYS);
        box.getChildren().addAll(center, bottom);
        if (hint != null) {
            Label h = new Label(hint);
            h.setStyle("-fx-text-fill: #777;");
            box.getChildren().add(h);
        }
        box.setPadding(new Insets(12));
        return box;
    }

    static Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    static List<JsonObject> list(JsonElement array) {
        return StreamSupport.stream(array.getAsJsonArray().spliterator(), false).map(JsonElement::getAsJsonObject).toList();
    }

    static GridPane form(Object... labelsAndFields) {
        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.setPadding(new Insets(10));
        for (int i = 0; i < labelsAndFields.length; i += 2) {
            grid.add(new Label((String) labelsAndFields[i]), 0, i / 2);
            Node field = (Node) labelsAndFields[i + 1];
            if (field instanceof Region r) r.setPrefWidth(240);
            grid.add(field, 1, i / 2);
        }
        return grid;
    }

    static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    static Double num(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsDouble();
    }

    static String money(double v) {
        return String.format("$%,.2f", v);
    }

    static void error(String message) {
        Alert a = new Alert(Alert.AlertType.ERROR, message);
        a.setHeaderText(null);
        a.show();
    }

    static void info(String message) {
        Alert a = new Alert(Alert.AlertType.INFORMATION, message);
        a.setHeaderText(null);
        a.show();
    }
}
