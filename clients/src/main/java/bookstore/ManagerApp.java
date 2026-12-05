package bookstore;

import com.google.gson.JsonObject;
import javafx.application.Application;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.time.LocalDate;
import java.util.Map;

import static bookstore.Ui.col;
import static bookstore.Ui.money;
import static bookstore.Ui.moneyCol;
import static bookstore.Ui.num;
import static bookstore.Ui.pane;
import static bookstore.Ui.spacer;
import static bookstore.Ui.str;

/** Manager desktop app (FR11): orders and payment status, book inventory, sales reports. */
public class ManagerApp extends Application {
    private Stage stage;
    /** Reload actions, run whenever their tab is opened so data changed elsewhere shows up. */
    private Runnable reloadOrders, rerunReport;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.stage = stage;
        stage.setTitle("Bookstore Manager");
        stage.setScene(new Scene(new Region(), 1100, 680));
        showLogin();
        stage.show();
    }

    private void showLogin() {
        stage.getScene().setRoot(Ui.login("Bookstore Manager", "manager", this::showMain));
    }

    private void showMain() {
        Tab ordersTab = new Tab("Orders", ordersPane());
        Tab reportsTab = new Tab("Reports", reportsPane());
        ordersTab.setOnSelectionChanged(e -> {
            if (ordersTab.isSelected()) reloadOrders.run();
        });
        reportsTab.setOnSelectionChanged(e -> {
            if (reportsTab.isSelected()) rerunReport.run();
        });
        TabPane tabs = new TabPane(ordersTab, new Tab("Books", booksPane()), reportsTab);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        stage.getScene().setRoot(new BorderPane(tabs, Ui.header("Bookstore Manager", this::showLogin), null, null, null));
    }

    // ---------- orders (FR12, FR13) ----------

    private Parent ordersPane() {
        TableView<JsonObject> orders = Ui.ordersTable(true);
        ComboBox<String> filter = new ComboBox<>();
        filter.getItems().addAll("All orders", "Pending", "Paid");
        filter.setValue("All orders");
        Button refresh = new Button("Refresh");
        Label count = new Label();

        Runnable load = reloadOrders = () -> {
            String status = filter.getValue().equals("All orders") ? "" : "?status=" + filter.getValue();
            Api.then(Api.get(Api.ORDERS + "/orders" + status), res -> {
                orders.getItems().setAll(Ui.list(res));
                count.setText(orders.getItems().size() + " orders");
            });
        };
        filter.setOnAction(e -> load.run());
        refresh.setOnAction(e -> load.run());

        Button paid = new Button("Mark as Paid");
        Button pending = new Button("Mark as Pending");
        Button bill = new Button("View / print bill");
        for (Button b : new Button[]{paid, pending, bill})
            b.disableProperty().bind(orders.getSelectionModel().selectedItemProperty().isNull());
        paid.setOnAction(e -> setStatus(orders, "Paid"));
        pending.setOnAction(e -> setStatus(orders, "Pending"));
        bill.setOnAction(e -> Ui.showBill(num(orders.getSelectionModel().getSelectedItem(), "id").intValue()));

        load.run();
        HBox top = new HBox(8, new Label("Show:"), filter, refresh, spacer(), count);
        top.setAlignment(Pos.CENTER_LEFT);
        return pane(top, orders, new HBox(8, paid, pending, bill), null);
    }

    private void setStatus(TableView<JsonObject> orders, String status) {
        JsonObject order = orders.getSelectionModel().getSelectedItem();
        Api.then(Api.json("PUT", Api.ORDERS + "/orders/" + num(order, "id").intValue() + "/status", Map.of("status", status)),
                res -> {
                    int i = orders.getItems().indexOf(order);
                    if (i >= 0) {
                        orders.getItems().set(i, res.getAsJsonObject());
                        orders.getSelectionModel().select(i);
                    }
                });
    }

    // ---------- books (FR14) ----------

    private Parent booksPane() {
        TextField query = new TextField();
        query.setPromptText("Search by title or author");
        HBox.setHgrow(query, Priority.ALWAYS);
        Button search = new Button("Search");
        search.setDefaultButton(true);

        TableView<JsonObject> books = Ui.table();
        books.getColumns().add(col("Title", b -> str(b, "title")));
        books.getColumns().add(col("Author", b -> str(b, "author")));
        books.getColumns().add(moneyCol("Price", b -> num(b, "price")));
        books.getColumns().add(col("Copies", b -> num(b, "copies").intValue()));

        Runnable load = () -> Api.then(Api.get(Api.BOOKS + "/books?q=" + Api.q(query.getText().trim())),
                res -> books.getItems().setAll(Ui.list(res)));
        search.setOnAction(e -> load.run());

        // Edit form: empty = new book, a selected row = edit that book.
        Label mode = new Label("New book");
        mode.setStyle("-fx-font-size: 14px; -fx-font-weight: bold;");
        TextField title = new TextField(), author = new TextField(), price = new TextField(), copies = new TextField();
        books.getSelectionModel().selectedItemProperty().addListener((obs, old, b) -> {
            mode.setText(b == null ? "New book" : "Edit book");
            title.setText(b == null ? "" : str(b, "title"));
            author.setText(b == null ? "" : str(b, "author"));
            price.setText(b == null ? "" : String.format("%.2f", num(b, "price")));
            copies.setText(b == null ? "" : String.valueOf(num(b, "copies").intValue()));
        });

        Button clear = new Button("New book");
        clear.setOnAction(e -> books.getSelectionModel().clearSelection());
        Button save = new Button("Save");
        save.setOnAction(e -> {
            double p;
            int c;
            try {
                p = Double.parseDouble(price.getText().replace("$", "").trim());
                c = Integer.parseInt(copies.getText().trim());
            } catch (NumberFormatException ex) {
                Ui.error("Price must be a number (e.g. 12.99) and copies a whole number.");
                return;
            }
            JsonObject editing = books.getSelectionModel().getSelectedItem();
            Map<String, Object> body = Map.of("title", title.getText(), "author", author.getText(), "price", p, "copies", c);
            save.setDisable(true);
            Api.then(editing == null
                            ? Api.json("POST", Api.BOOKS + "/books", body)
                            : Api.json("PUT", Api.BOOKS + "/books/" + str(editing, "id"), body),
                    res -> {
                        JsonObject saved = res.getAsJsonObject();
                        int i = books.getItems().indexOf(editing);
                        if (i >= 0) books.getItems().set(i, saved);
                        else books.getItems().add(0, saved);
                        books.getSelectionModel().select(saved);
                        Ui.info("Saved \"" + str(saved, "title") + "\".");
                    }, () -> save.setDisable(false));
        });

        VBox form = new VBox(10, mode, Ui.form("Title", title, "Author", author, "Price ($)", price, "Copies", copies),
                new HBox(8, save, clear));
        form.setPadding(new Insets(0, 0, 0, 12));
        form.setPrefWidth(340);

        load.run();
        BorderPane root = new BorderPane(pane(new HBox(8, query, search), books, new Label(
                "Select a book to edit it, or click \"New book\" to add one."), null));
        root.setRight(form);
        root.setPadding(new Insets(0, 12, 0, 0));
        return root;
    }

    // ---------- reports (extra credit) ----------

    private Parent reportsPane() {
        DatePicker from = new DatePicker(LocalDate.now().minusDays(29));
        DatePicker to = new DatePicker(LocalDate.now());
        Button run = new Button("Run report");
        Label summary = new Label();
        summary.setStyle("-fx-font-size: 14px; -fx-font-weight: bold;");

        TableView<JsonObject> best = Ui.table();
        best.getColumns().add(col("Title", b -> str(b, "title")));
        best.getColumns().add(col("Author", b -> str(b, "author")));
        best.getColumns().add(col("Copies sold", b -> num(b, "copies_sold").intValue()));
        best.getColumns().add(moneyCol("Revenue", b -> num(b, "revenue")));
        TableView<JsonObject> orders = Ui.ordersTable(true);

        run.setOnAction(e -> {
            if (from.getValue() == null || to.getValue() == null) {
                Ui.error("Pick both dates.");
                return;
            }
            String range = "?from=" + from.getValue() + "&to=" + to.getValue();
            Api.then(Api.get(Api.ORDERS + "/reports/sales" + range), res -> {
                JsonObject r = res.getAsJsonObject();
                summary.setText(num(r, "order_count").intValue() + " orders   ·   revenue " + money(num(r, "revenue"))
                        + "   ·   paid " + money(num(r, "paid_revenue")));
                orders.getItems().setAll(Ui.list(r.get("orders")));
            });
            Api.then(Api.get(Api.ORDERS + "/reports/bestsellers" + range + "&limit=10"),
                    res -> best.getItems().setAll(Ui.list(res.getAsJsonObject().get("books"))));
        });
        rerunReport = run::fire;
        run.fire();

        HBox top = new HBox(8, new Label("From"), from, new Label("to"), to, run, spacer(), summary);
        top.setAlignment(Pos.CENTER_LEFT);
        VBox.setVgrow(best, Priority.ALWAYS);
        VBox.setVgrow(orders, Priority.ALWAYS);
        VBox root = new VBox(10, top, new Label("Best sellers"), best, new Label("Orders in this period"), orders);
        root.setPadding(new Insets(12));
        return root;
    }
}
