package bookstore;

import com.google.gson.JsonObject;
import javafx.application.Application;
import javafx.beans.binding.Bindings;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.Spinner;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.util.List;
import java.util.Map;

import static bookstore.Ui.col;
import static bookstore.Ui.money;
import static bookstore.Ui.moneyCol;
import static bookstore.Ui.num;
import static bookstore.Ui.pane;
import static bookstore.Ui.spacer;
import static bookstore.Ui.str;

/** Customer desktop app: search books, fill a cart, place orders, see order history, write reviews. */
public class CustomerApp extends Application {
    private Stage stage;
    /** Cart lines are book JSON objects with an extra "qty" field. */
    private final ObservableList<JsonObject> cart = FXCollections.observableArrayList();
    private TableView<JsonObject> orders;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.stage = stage;
        stage.setTitle("Online Bookstore");
        stage.setScene(new Scene(new Region(), 1000, 650));
        showLogin();
        stage.show();
    }

    private void showLogin() {
        cart.clear();
        stage.getScene().setRoot(Ui.login("Online Bookstore", "customer", this::showMain));
    }

    private void showMain() {
        Tab cartTab = new Tab("Cart (0)", cartPane());
        cart.addListener((ListChangeListener<JsonObject>) c -> cartTab.setText("Cart (" + cart.size() + ")"));
        Tab ordersTab = new Tab("My Orders", ordersPane());
        ordersTab.setOnSelectionChanged(e -> {
            if (ordersTab.isSelected()) loadOrders();
        });
        TabPane tabs = new TabPane(new Tab("Search", searchPane()), cartTab, ordersTab);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        stage.getScene().setRoot(new BorderPane(tabs, Ui.header("Online Bookstore", this::showLogin), null, null, null));
    }

    // ---------- search (FR4, FR5, FR6) ----------

    private Parent searchPane() {
        TextField query = new TextField();
        query.setPromptText("Search by title or author");
        HBox.setHgrow(query, Priority.ALWAYS);
        Button search = new Button("Search");
        search.setDefaultButton(true);

        TableView<JsonObject> results = Ui.table();
        results.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        results.getColumns().add(col("Title", b -> str(b, "title")));
        results.getColumns().add(col("Author", b -> str(b, "author")));
        results.getColumns().add(moneyCol("Price", b -> num(b, "price")));
        results.getColumns().add(col("In stock", b -> num(b, "copies").intValue()));
        results.getColumns().add(col("Rating", b -> b.get("rating").isJsonNull() ? "No reviews"
                : String.format("★ %.1f (%d)", num(b, "rating"), num(b, "review_count").intValue())));

        Label status = new Label();
        Runnable runSearch = () -> {
            search.setDisable(true);
            status.setText("Searching...");
            Api.then(Api.get(Api.BOOKS + "/books?q=" + Api.q(query.getText().trim())), res -> {
                results.getItems().setAll(Ui.list(res));
                status.setText(results.getItems().size() + " books found");
            }, () -> search.setDisable(false));
        };
        search.setOnAction(e -> runSearch.run());

        Spinner<Integer> qty = new Spinner<>(1, 99, 1);
        qty.setPrefWidth(80);
        Button add = new Button("Add selected to cart");
        add.disableProperty().bind(Bindings.isEmpty(results.getSelectionModel().getSelectedItems()));
        add.setOnAction(e -> {
            List<JsonObject> picked = List.copyOf(results.getSelectionModel().getSelectedItems());
            picked.forEach(b -> addToCart(b, qty.getValue()));
            status.setText("Added " + picked.size() + " book(s) to the cart");
        });
        Button reviews = new Button("Reviews...");
        reviews.disableProperty().bind(results.getSelectionModel().selectedItemProperty().isNull());
        reviews.setOnAction(e -> showReviews(results.getSelectionModel().getSelectedItem(), runSearch));

        runSearch.run(); // show the whole catalog to start with
        HBox top = new HBox(8, query, search);
        HBox bottom = new HBox(8, new Label("Qty:"), qty, add, reviews, spacer(), status);
        bottom.setAlignment(Pos.CENTER_LEFT);
        return pane(top, results, bottom, "Tip: Ctrl/Shift-click to select several books.");
    }

    private void addToCart(JsonObject book, int qty) {
        for (int i = 0; i < cart.size(); i++) {
            if (str(cart.get(i), "id").equals(str(book, "id"))) {
                JsonObject line = cart.get(i).deepCopy();
                line.addProperty("qty", num(line, "qty").intValue() + qty);
                cart.set(i, line);
                return;
            }
        }
        JsonObject line = book.deepCopy();
        line.addProperty("qty", qty);
        cart.add(line);
    }

    // ---------- cart and checkout (FR7, FR8) ----------

    private Parent cartPane() {
        TableView<JsonObject> table = Ui.table();
        table.setItems(cart);
        table.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        table.getColumns().add(col("Title", l -> str(l, "title")));
        table.getColumns().add(col("Author", l -> str(l, "author")));
        table.getColumns().add(moneyCol("Price", l -> num(l, "price")));
        table.getColumns().add(col("Qty", l -> num(l, "qty").intValue()));
        table.getColumns().add(moneyCol("Subtotal", l -> num(l, "price") * num(l, "qty")));

        Label total = new Label("Total: " + money(0));
        total.setStyle("-fx-font-size: 16px; -fx-font-weight: bold;");
        cart.addListener((ListChangeListener<JsonObject>) c -> total.setText("Total: " + money(
                cart.stream().mapToDouble(l -> num(l, "price") * num(l, "qty")).sum())));

        Button remove = new Button("Remove selected");
        remove.disableProperty().bind(Bindings.isEmpty(table.getSelectionModel().getSelectedItems()));
        remove.setOnAction(e -> cart.removeAll(List.copyOf(table.getSelectionModel().getSelectedItems())));

        SimpleBooleanProperty placing = new SimpleBooleanProperty(false);
        Button place = new Button("Place order");
        place.setDefaultButton(true);
        place.disableProperty().bind(Bindings.isEmpty(cart).or(placing)); // no double orders from double clicks
        place.setOnAction(e -> {
            placing.set(true);
            List<Map<String, Object>> items = cart.stream()
                    .map(l -> Map.<String, Object>of("book_id", str(l, "id"), "qty", num(l, "qty").intValue()))
                    .toList();
            Api.then(Api.json("POST", Api.ORDERS + "/orders", Map.of("items", items)), res -> {
                JsonObject order = res.getAsJsonObject();
                int id = num(order, "id").intValue();
                cart.clear();
                Ui.info("Order #" + id + " placed. Total due: " + money(num(order, "total"))
                        + ".\nA copy of the bill has been emailed to " + str(order, "email") + ".");
                Ui.showBill(id);
            }, () -> placing.set(false));
        });

        HBox bottom = new HBox(10, remove, spacer(), total, place);
        bottom.setAlignment(Pos.CENTER_LEFT);
        return pane(null, table, bottom, null);
    }

    // ---------- order history (extra credit) ----------

    private Parent ordersPane() {
        orders = Ui.ordersTable(false);
        Button refresh = new Button("Refresh");
        refresh.setOnAction(e -> loadOrders());
        Button bill = new Button("View bill");
        bill.disableProperty().bind(orders.getSelectionModel().selectedItemProperty().isNull());
        bill.setOnAction(e -> Ui.showBill(num(orders.getSelectionModel().getSelectedItem(), "id").intValue()));
        return pane(null, orders, new HBox(10, refresh, bill), null);
    }

    private void loadOrders() {
        Api.then(Api.get(Api.ORDERS + "/orders/mine"), res -> orders.getItems().setAll(Ui.list(res)));
    }

    // ---------- reviews (extra credit) ----------

    private void showReviews(JsonObject book, Runnable afterReview) {
        String url = Api.BOOKS + "/books/" + str(book, "id");
        Label summary = new Label();
        summary.setStyle("-fx-font-size: 14px; -fx-font-weight: bold;");
        ListView<String> list = new ListView<>();
        list.setPlaceholder(new Label("No reviews yet. Be the first!"));
        Runnable load = () -> Api.then(Api.get(url), res -> {
            JsonObject b = res.getAsJsonObject();
            summary.setText(b.get("rating").isJsonNull() ? "Not rated yet"
                    : String.format("Average rating: ★ %.1f from %d review(s)", num(b, "rating"), num(b, "review_count").intValue()));
            list.getItems().setAll(Ui.list(b.get("reviews")).stream().map(r -> {
                int stars = num(r, "rating").intValue();
                String text = "★".repeat(stars) + "☆".repeat(5 - stars) + "   " + str(r, "username");
                return str(r, "comment").isEmpty() ? text : text + ":  " + str(r, "comment");
            }).toList());
        });

        ChoiceBox<Integer> rating = new ChoiceBox<>(FXCollections.observableArrayList(5, 4, 3, 2, 1));
        rating.setValue(5);
        TextArea comment = new TextArea();
        comment.setPromptText("Optional comment");
        comment.setMinHeight(70);
        comment.setWrapText(true);
        Button submit = new Button("Submit review");
        submit.setOnAction(e -> {
            submit.setDisable(true);
            Api.then(Api.json("POST", url + "/reviews", Map.of("rating", rating.getValue(), "comment", comment.getText())),
                    ok -> {
                        comment.clear();
                        load.run();
                        afterReview.run();
                    }, () -> submit.setDisable(false));
        });

        VBox root = new VBox(10, summary, list, new Label("Your review (replaces any earlier one):"),
                new HBox(8, new Label("Stars:"), rating), comment, submit);
        root.setPadding(new Insets(12));
        VBox.setVgrow(list, Priority.ALWAYS);
        Stage dialog = new Stage();
        dialog.initOwner(stage);
        dialog.setTitle("Reviews: " + str(book, "title"));
        dialog.setScene(new Scene(root, 480, 520));
        dialog.show();
        load.run();
    }
}
