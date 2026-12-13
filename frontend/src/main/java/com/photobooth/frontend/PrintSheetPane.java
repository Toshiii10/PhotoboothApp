package com.photobooth.frontend;

import java.awt.BasicStroke;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.print.PageFormat;
import java.awt.print.Printable;
import java.awt.print.PrinterJob;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import javax.imageio.ImageIO;
import javax.print.attribute.HashPrintRequestAttributeSet;
import javax.print.attribute.PrintRequestAttributeSet;
import javax.print.attribute.standard.MediaSizeName;
import javax.print.attribute.standard.OrientationRequested;

import com.photobooth.frontend.BackendClient.PhotoItem;

import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Spinner;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

/**
 * A4 Print Sheet Composer tab.
 * Lets users pick strip/photo size presets, add photos from the gallery, reorder/duplicate slots,
 * preview the A4 sheet with optional cut lines, print directly to an A4 printer, or export 300 DPI PNG.
 */
public class PrintSheetPane extends HBox {

    public enum PaperSize {
        A4("A4 (210×297 mm)", 2480, 3508, MediaSizeName.ISO_A4),
        LETTER("Letter (8.5×11 in)", 2550, 3300, MediaSizeName.NA_LETTER),
        FOLIO("Folio (8×13 in)", 2400, 3900, MediaSizeName.FOLIO);

        final String label;
        final int shortPx; // 300 DPI
        final int longPx;  // 300 DPI
        final MediaSizeName media;

        PaperSize(String label, int shortPx, int longPx, MediaSizeName media) {
            this.label = label;
            this.shortPx = shortPx;
            this.longPx = longPx;
            this.media = media;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public enum StripPreset {
        STRIP_4("Classic 2×6\" Strip (4 per sheet)", 4, 1, false),
        STRIP_3("Wide 2×6\" Strip (3 per sheet)", 3, 1, false),
        POSTCARD_2("4×6\" Photo / Grid (2 per sheet)", 1, 2, false),
        GRID_2X2("4×5\" / Square (4 per sheet)", 2, 2, false),
        WALLET_6("Wallet 3×4\" (6 per sheet)", 3, 2, false),
        MINI_8("Mini 2×3\" (8 per sheet)", 4, 2, true),
        FULL_PAGE("Full Page (1 per sheet)", 1, 1, false),
        CUSTOM("Custom Grid...", 2, 2, false);

        final String label;
        final int cols;
        final int rows;
        final boolean landscape;

        StripPreset(String label, int cols, int rows, boolean landscape) {
            this.label = label;
            this.cols = cols;
            this.rows = rows;
            this.landscape = landscape;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private record SlotEntry(PhotoItem photo) {
        @Override
        public String toString() {
            String cap = (photo.caption() == null || photo.caption().isBlank()) ? "" : " — " + photo.caption();
            return "#" + photo.id() + " " + photo.frameName() + cap;
        }
    }

    private final BackendClient backend;
    private final Stage ownerStage;
    private final Consumer<String> statusSink;

    // Caches
    private final Map<Long, Image> fxImageCache = new HashMap<>();
    private final Map<Long, BufferedImage> awtImageCache = new HashMap<>();

    // State
    private final List<SlotEntry> slots = new ArrayList<>();
    private PaperSize paperSize = PaperSize.A4;
    private int cols = 4;
    private int rows = 1;
    private boolean landscape = false;
    private boolean showCutLines = true;

    // UI Controls
    private final FlowPane libraryGrid = new FlowPane(10, 10);
    private final ComboBox<PaperSize> paperSizeCombo = new ComboBox<>();
    private final ComboBox<StripPreset> presetCombo = new ComboBox<>();
    private final Spinner<Integer> colsSpinner = new Spinner<>(1, 6, 4);
    private final Spinner<Integer> rowsSpinner = new Spinner<>(1, 4, 1);
    private final HBox customGridRow = new HBox(8);
    private final ComboBox<String> orientationCombo = new ComboBox<>();
    private final CheckBox cutLinesCheck = new CheckBox("Show cut lines");
    private final Canvas previewCanvas = new Canvas(400, 566);
    private final Label sheetInfoLabel = new Label("A4 Portrait • 0 / 4 slots filled");
    private final ListView<SlotEntry> orderListView = new ListView<>();

    private boolean updatingPreset = false;

    public PrintSheetPane(BackendClient backend, Stage ownerStage, Consumer<String> statusSink) {
        super(16);
        this.backend = backend;
        this.ownerStage = ownerStage;
        this.statusSink = statusSink;

        setPadding(new Insets(16));
        getChildren().addAll(buildLibraryColumn(), buildPreviewColumn(), buildOrderColumn());
        applyPreset(StripPreset.STRIP_4);
    }

    // ========================================================================= Columns

    private VBox buildLibraryColumn() {
        Label title = sectionLabel("1. Pick Photos to Print");
        Label hint = mutedLabel("Click a photo to add it to the A4 sheet.");

        Button refreshBtn = new Button("↻ Refresh");
        refreshBtn.getStyleClass().add("secondary-btn");
        refreshBtn.setOnAction(e -> refreshLibrary());

        HBox top = new HBox(8, title, spacer(), refreshBtn);
        top.setAlignment(Pos.CENTER_LEFT);

        libraryGrid.setPadding(new Insets(4));
        ScrollPane scroll = new ScrollPane(libraryGrid);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        VBox.setVgrow(scroll, Priority.ALWAYS);

        VBox col = new VBox(10, top, hint, scroll);
        col.getStyleClass().add("card-pane");
        col.setPrefWidth(290);
        col.setMinWidth(260);
        return col;
    }

    private VBox buildPreviewColumn() {
        paperSizeCombo.getItems().setAll(PaperSize.values());
        paperSizeCombo.setValue(PaperSize.A4);
        paperSizeCombo.setOnAction(e -> {
            if (paperSizeCombo.getValue() != null) {
                paperSize = paperSizeCombo.getValue();
                redrawPreview();
            }
        });

        presetCombo.getItems().setAll(StripPreset.values());
        presetCombo.setValue(StripPreset.STRIP_4);
        presetCombo.setMaxWidth(Double.MAX_VALUE);
        presetCombo.setOnAction(e -> {
            if (!updatingPreset && presetCombo.getValue() != null) {
                applyPreset(presetCombo.getValue());
            }
        });

        orientationCombo.getItems().setAll("Portrait", "Landscape");
        orientationCombo.setValue("Portrait");
        orientationCombo.setOnAction(e -> {
            landscape = orientationCombo.getSelectionModel().getSelectedIndex() == 1;
            redrawPreview();
        });

        colsSpinner.setPrefWidth(65);
        rowsSpinner.setPrefWidth(65);
        colsSpinner.valueProperty().addListener((o, ov, nv) -> {
            if (!updatingPreset && nv != null) {
                cols = nv;
                redrawPreview();
            }
        });
        rowsSpinner.valueProperty().addListener((o, ov, nv) -> {
            if (!updatingPreset && nv != null) {
                rows = nv;
                redrawPreview();
            }
        });
        customGridRow.getChildren().addAll(new Label("Cols:"), colsSpinner, new Label("Rows:"), rowsSpinner);
        customGridRow.setAlignment(Pos.CENTER_LEFT);
        customGridRow.setVisible(false);
        customGridRow.setManaged(false);

        cutLinesCheck.setSelected(true);
        cutLinesCheck.setOnAction(e -> {
            showCutLines = cutLinesCheck.isSelected();
            redrawPreview();
        });

        HBox paperRow = new HBox(10, paperSizeCombo, orientationCombo, cutLinesCheck);
        paperRow.setAlignment(Pos.CENTER_LEFT);

        HBox presetRow = new HBox(10, presetCombo);
        presetRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(presetCombo, Priority.ALWAYS);

        StackPane canvasWrap = new StackPane(previewCanvas);
        canvasWrap.setPadding(new Insets(12));
        canvasWrap.setStyle("-fx-background-color: #0b0d14; -fx-background-radius: 12;");
        VBox.setVgrow(canvasWrap, Priority.ALWAYS);

        sheetInfoLabel.getStyleClass().add("muted-label");

        VBox col = new VBox(10, sectionLabel("2. Print Sheet Preview"), paperRow, presetRow, customGridRow, canvasWrap, sheetInfoLabel);
        col.setAlignment(Pos.TOP_CENTER);
        col.getStyleClass().add("card-pane");
        HBox.setHgrow(col, Priority.ALWAYS);
        return col;
    }

    private VBox buildOrderColumn() {
        Label title = sectionLabel("3. Print Order & Actions");
        Label hint = mutedLabel("Reorder slots to arrange how strips print on A4.");

        orderListView.setPlaceholder(mutedLabel("No photos added yet.\nClick photos on the left to add."));
        orderListView.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(SlotEntry item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                    setGraphic(null);
                } else {
                    int idx = getIndex() + 1;
                    int max = cols * rows;
                    String overflow = idx > max ? " (overflow)" : "";
                    setText("Slot " + idx + ": " + item + overflow);
                }
            }
        });
        VBox.setVgrow(orderListView, Priority.ALWAYS);

        Button upBtn = new Button("↑ Move Up");
        upBtn.getStyleClass().add("secondary-btn");
        upBtn.setMaxWidth(Double.MAX_VALUE);
        upBtn.setOnAction(e -> moveSelected(-1));

        Button downBtn = new Button("↓ Move Down");
        downBtn.getStyleClass().add("secondary-btn");
        downBtn.setMaxWidth(Double.MAX_VALUE);
        downBtn.setOnAction(e -> moveSelected(1));

        HBox moveRow = new HBox(8, upBtn, downBtn);
        HBox.setHgrow(upBtn, Priority.ALWAYS);
        HBox.setHgrow(downBtn, Priority.ALWAYS);

        Button dupBtn = new Button("⧉ Duplicate");
        dupBtn.getStyleClass().add("secondary-btn");
        dupBtn.setMaxWidth(Double.MAX_VALUE);
        dupBtn.setOnAction(e -> duplicateSelected());

        Button fillBtn = new Button("⊞ Fill A4");
        fillBtn.getStyleClass().add("secondary-btn");
        fillBtn.setMaxWidth(Double.MAX_VALUE);
        fillBtn.setOnAction(e -> fillSheetWithSelected());

        HBox copyRow = new HBox(8, dupBtn, fillBtn);
        HBox.setHgrow(dupBtn, Priority.ALWAYS);
        HBox.setHgrow(fillBtn, Priority.ALWAYS);

        Button removeBtn = new Button("✕ Remove");
        removeBtn.getStyleClass().add("danger-btn");
        removeBtn.setMaxWidth(Double.MAX_VALUE);
        removeBtn.setOnAction(e -> removeSelected());

        Button clearBtn = new Button("Clear All");
        clearBtn.getStyleClass().add("danger-btn");
        clearBtn.setMaxWidth(Double.MAX_VALUE);
        clearBtn.setOnAction(e -> {
            slots.clear();
            syncOrderList(-1);
            redrawPreview();
        });

        HBox removeRow = new HBox(8, removeBtn, clearBtn);
        HBox.setHgrow(removeBtn, Priority.ALWAYS);
        HBox.setHgrow(clearBtn, Priority.ALWAYS);

        Button printBtn = new Button("🖨  Print Sheet");
        printBtn.getStyleClass().add("primary-btn");
        printBtn.setMaxWidth(Double.MAX_VALUE);
        printBtn.setOnAction(e -> printA4Sheet());

        Button exportBtn = new Button("💾  Export PNG (300 DPI)");
        exportBtn.getStyleClass().add("secondary-btn");
        exportBtn.setMaxWidth(Double.MAX_VALUE);
        exportBtn.setOnAction(e -> exportA4Png());

        VBox col = new VBox(10, title, hint, orderListView, moveRow, copyRow, removeRow,
                new Separator(), printBtn, exportBtn);
        col.getStyleClass().add("card-pane");
        col.setPrefWidth(300);
        col.setMinWidth(270);
        return col;
    }

    // ========================================================================= Public API

    public void refreshLibrary() {
        Thread t = new Thread(() -> {
            try {
                List<PhotoItem> list = backend.getPhotos();
                Platform.runLater(() -> {
                    libraryGrid.getChildren().clear();
                    if (list.isEmpty()) {
                        libraryGrid.getChildren().add(mutedLabel("No saved photos yet."));
                        return;
                    }
                    for (PhotoItem p : list) {
                        libraryGrid.getChildren().add(createLibraryCard(p));
                    }
                });
            } catch (Exception e) {
                Platform.runLater(() -> setStatus("Could not load photos for printing: " + e.getMessage()));
            }
        }, "print-library-loader");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Adds a photo to the A4 print queue (e.g., from Booth Studio or Gallery).
     */
    public void addPhotoToSheet(PhotoItem photo) {
        if (photo == null) return;
        slots.add(new SlotEntry(photo));
        syncOrderList(slots.size() - 1);
        ensureImageLoaded(photo);
        redrawPreview();
        setStatus("Added Photo #" + photo.id() + " to A4 print sheet (Slot " + slots.size() + ").");
    }

    // ========================================================================= Slot & Preset Logic

    private void applyPreset(StripPreset preset) {
        updatingPreset = true;
        try {
            boolean custom = preset == StripPreset.CUSTOM;
            customGridRow.setVisible(custom);
            customGridRow.setManaged(custom);
            if (!custom) {
                cols = preset.cols;
                rows = preset.rows;
                landscape = preset.landscape;
                colsSpinner.getValueFactory().setValue(cols);
                rowsSpinner.getValueFactory().setValue(rows);
                orientationCombo.getSelectionModel().select(landscape ? 1 : 0);
            }
        } finally {
            updatingPreset = false;
        }
        syncOrderList(orderListView.getSelectionModel().getSelectedIndex());
        redrawPreview();
    }

    private void moveSelected(int delta) {
        int idx = orderListView.getSelectionModel().getSelectedIndex();
        int target = idx + delta;
        if (idx < 0 || target < 0 || target >= slots.size()) return;
        SlotEntry entry = slots.remove(idx);
        slots.add(target, entry);
        syncOrderList(target);
        redrawPreview();
    }

    private void duplicateSelected() {
        int idx = orderListView.getSelectionModel().getSelectedIndex();
        if (idx < 0 && !slots.isEmpty()) idx = slots.size() - 1;
        if (idx < 0) return;
        slots.add(idx + 1, slots.get(idx));
        syncOrderList(idx + 1);
        redrawPreview();
    }

    private void fillSheetWithSelected() {
        if (slots.isEmpty()) {
            setStatus("Add at least one photo first before clicking Fill A4.");
            return;
        }
        int idx = orderListView.getSelectionModel().getSelectedIndex();
        SlotEntry source = idx >= 0 ? slots.get(idx) : slots.get(0);
        int capacity = cols * rows;
        while (slots.size() < capacity) {
            slots.add(source);
        }
        syncOrderList(slots.size() - 1);
        redrawPreview();
        setStatus("Filled all " + capacity + " A4 slots.");
    }

    private void removeSelected() {
        int idx = orderListView.getSelectionModel().getSelectedIndex();
        if (idx < 0 || idx >= slots.size()) return;
        slots.remove(idx);
        syncOrderList(Math.min(idx, slots.size() - 1));
        redrawPreview();
    }

    private void syncOrderList(int selectIndex) {
        orderListView.getItems().setAll(slots);
        if (selectIndex >= 0 && selectIndex < slots.size()) {
            orderListView.getSelectionModel().select(selectIndex);
        }
    }

    private VBox createLibraryCard(PhotoItem p) {
        ImageView thumb = new ImageView();
        thumb.setFitWidth(105);
        thumb.setFitHeight(130);
        thumb.setPreserveRatio(true);

        Label name = new Label("#" + p.id() + " " + p.frameName());
        name.setStyle("-fx-font-size: 11px; -fx-font-weight: bold;");
        name.setMaxWidth(105);

        VBox card = new VBox(5, new StackPane(thumb), name);
        card.setAlignment(Pos.TOP_CENTER);
        card.setPrefWidth(118);
        card.getStyleClass().add("choice-tile");
        card.setOnMouseClicked(e -> addPhotoToSheet(p));

        Thread loader = new Thread(() -> {
            try {
                byte[] bytes = backend.getPhotoThumbnail(p.id());
                Image img = new Image(new ByteArrayInputStream(bytes));
                Platform.runLater(() -> thumb.setImage(img));
            } catch (Exception ignored) {}
        });
        loader.setDaemon(true);
        loader.start();
        return card;
    }

    private void ensureImageLoaded(PhotoItem p) {
        if (fxImageCache.containsKey(p.id()) && awtImageCache.containsKey(p.id())) return;
        Thread t = new Thread(() -> {
            try {
                byte[] bytes = backend.getPhotoImage(p.id());
                BufferedImage awt = ImageIO.read(new ByteArrayInputStream(bytes));
                if (awt != null) {
                    Image fx = SwingFXUtils.toFXImage(awt, null);
                    Platform.runLater(() -> {
                        awtImageCache.put(p.id(), awt);
                        fxImageCache.put(p.id(), fx);
                        redrawPreview();
                    });
                }
            } catch (Exception ignored) {}
        }, "print-img-loader-" + p.id());
        t.setDaemon(true);
        t.start();
    }

    // ========================================================================= A4 Preview & High-Res Render

    private void redrawPreview() {
        double ratio = (double) paperSize.shortPx / paperSize.longPx;
        double maxLong = 540;
        double w = landscape ? maxLong : Math.round(maxLong * ratio);
        double h = landscape ? Math.round(maxLong * ratio) : maxLong;
        previewCanvas.setWidth(w);
        previewCanvas.setHeight(h);

        GraphicsContext g = previewCanvas.getGraphicsContext2D();
        g.setFill(Color.WHITE);
        g.fillRect(0, 0, w, h);

        double margin = w * 0.03;
        double gap = w * 0.015;
        double cellW = (w - 2 * margin - (cols - 1) * gap) / cols;
        double cellH = (h - 2 * margin - (rows - 1) * gap) / rows;

        int capacity = cols * rows;
        for (int i = 0; i < capacity; i++) {
            int c = i % cols;
            int r = i / cols;
            double x = margin + c * (cellW + gap);
            double y = margin + r * (cellH + gap);

            if (i < slots.size()) {
                PhotoItem p = slots.get(i).photo();
                Image img = fxImageCache.get(p.id());
                if (img != null) {
                    drawContainFX(g, img, x, y, cellW, cellH);
                } else {
                    g.setFill(Color.web("#e2e8f0"));
                    g.fillRect(x, y, cellW, cellH);
                    g.setFill(Color.web("#475569"));
                    g.setFont(Font.font("Segoe UI", FontWeight.BOLD, 12));
                    g.fillText("Loading #" + p.id() + "...", x + 8, y + cellH / 2);
                }
            } else {
                g.setFill(Color.web("#f8fafc"));
                g.fillRect(x, y, cellW, cellH);
                g.setFill(Color.web("#94a3b8"));
                g.setFont(Font.font("Segoe UI", FontWeight.BOLD, 14));
                g.fillText("Slot " + (i + 1), x + cellW / 2 - 20, y + cellH / 2 + 5);
            }

            if (showCutLines) {
                g.setStroke(Color.web("#94a3b8"));
                g.setLineWidth(1.0);
                g.setLineDashes(5, 4);
                g.strokeRect(x, y, cellW, cellH);
                g.setLineDashes();
            }
        }

        String orient = landscape ? "Landscape" : "Portrait";
        int shown = Math.min(slots.size(), capacity);
        String extra = slots.size() > capacity ? " (" + (slots.size() - capacity) + " overflow)" : "";
        sheetInfoLabel.setText(paperSize.label + " " + orient + " • " + cols + "×" + rows + " grid • "
                + shown + " / " + capacity + " slots filled" + extra);
    }

    private void drawContainFX(GraphicsContext g, Image img, double x, double y, double w, double h) {
        double scale = Math.min(w / img.getWidth(), h / img.getHeight());
        double dw = img.getWidth() * scale;
        double dh = img.getHeight() * scale;
        g.drawImage(img, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh);
    }

    /**
     * Renders the full 300 DPI A4 sheet as a BufferedImage for printing or PNG export.
     */
    private BufferedImage renderHighResA4() {
        int w = landscape ? paperSize.longPx : paperSize.shortPx;
        int h = landscape ? paperSize.shortPx : paperSize.longPx;

        BufferedImage sheet = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, w, h);

        double margin = w * 0.03;
        double gap = w * 0.015;
        double cellW = (w - 2 * margin - (cols - 1) * gap) / cols;
        double cellH = (h - 2 * margin - (rows - 1) * gap) / rows;

        int capacity = cols * rows;
        for (int i = 0; i < capacity; i++) {
            int c = i % cols;
            int r = i / cols;
            double x = margin + c * (cellW + gap);
            double y = margin + r * (cellH + gap);

            if (i < slots.size()) {
                BufferedImage img = awtImageCache.get(slots.get(i).photo().id());
                if (img != null) {
                    double scale = Math.min(cellW / img.getWidth(), cellH / img.getHeight());
                    double dw = img.getWidth() * scale;
                    double dh = img.getHeight() * scale;
                    AffineTransform at = new AffineTransform();
                    at.translate(x + (cellW - dw) / 2, y + (cellH - dh) / 2);
                    at.scale(scale, scale);
                    g.drawImage(img, at, null);
                }
            }

            if (showCutLines) {
                g.setColor(new java.awt.Color(170, 175, 185));
                g.setStroke(new BasicStroke(2.0f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                        10f, new float[]{14f, 10f}, 0f));
                g.drawRect((int) Math.round(x), (int) Math.round(y),
                        (int) Math.round(cellW), (int) Math.round(cellH));
            }
        }
        g.dispose();
        return sheet;
    }

    // ========================================================================= Print & Export

    private void printA4Sheet() {
        if (slots.isEmpty()) {
            setStatus("Add at least one photo to the A4 sheet before printing.");
            return;
        }
        setStatus("Preparing A4 print job...");
        Thread t = new Thread(() -> {
            try {
                BufferedImage sheet = renderHighResA4();
                PrinterJob job = PrinterJob.getPrinterJob();
                job.setJobName("Photobooth " + paperSize.name() + " Sheet");

                PrintRequestAttributeSet attrs = new HashPrintRequestAttributeSet();
                attrs.add(paperSize.media);
                attrs.add(landscape ? OrientationRequested.LANDSCAPE : OrientationRequested.PORTRAIT);

                job.setPrintable((graphics, pageFormat, pageIndex) -> {
                    if (pageIndex > 0) return Printable.NO_SUCH_PAGE;
                    Graphics2D g2 = (Graphics2D) graphics;
                    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    double pw = pageFormat.getImageableWidth();
                    double ph = pageFormat.getImageableHeight();
                    double scale = Math.min(pw / sheet.getWidth(), ph / sheet.getHeight());
                    double dw = sheet.getWidth() * scale;
                    double dh = sheet.getHeight() * scale;
                    double ox = pageFormat.getImageableX() + (pw - dw) / 2;
                    double oy = pageFormat.getImageableY() + (ph - dh) / 2;
                    g2.drawImage(sheet, (int) Math.round(ox), (int) Math.round(oy),
                            (int) Math.round(dw), (int) Math.round(dh), null);
                    return Printable.PAGE_EXISTS;
                });

                if (job.printDialog(attrs)) {
                    job.print(attrs);
                    Platform.runLater(() -> setStatus("Sent A4 sheet to printer!"));
                } else {
                    Platform.runLater(() -> setStatus("Print cancelled."));
                }
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    setStatus("Print failed: " + ex.getMessage());
                    new Alert(Alert.AlertType.ERROR, "Could not print: " + ex.getMessage(), ButtonType.OK).showAndWait();
                });
            }
        }, "a4-printer");
        t.setDaemon(true);
        t.start();
    }

    private void exportA4Png() {
        if (slots.isEmpty()) {
            setStatus("Add at least one photo to the A4 sheet before exporting.");
            return;
        }
        FileChooser fc = new FileChooser();
        fc.setTitle("Export " + paperSize.label + " Print Sheet (300 DPI PNG)");
        fc.setInitialFileName("photobooth-" + paperSize.name().toLowerCase() + "-sheet.png");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG Image", "*.png"));
        File out = fc.showSaveDialog(ownerStage);
        if (out == null) return;

        setStatus("Rendering 300 DPI A4 sheet...");
        Thread t = new Thread(() -> {
            try {
                BufferedImage sheet = renderHighResA4();
                ImageIO.write(sheet, "png", out);
                Platform.runLater(() -> setStatus("Exported A4 sheet to " + out.getAbsolutePath()));
            } catch (Exception ex) {
                Platform.runLater(() -> setStatus("Export failed: " + ex.getMessage()));
            }
        }, "a4-exporter");
        t.setDaemon(true);
        t.start();
    }

    // ========================================================================= Helpers

    private Label sectionLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("section-title");
        return l;
    }

    private Label mutedLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("muted-label");
        return l;
    }

    private Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    private void setStatus(String msg) {
        if (statusSink != null) statusSink.accept(msg);
    }
}
