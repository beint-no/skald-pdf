package org.skaldpdf.layout.internal;

import org.jspecify.annotations.Nullable;
import org.skaldpdf.colors.Color;
import org.skaldpdf.colors.ColorConstants;
import org.skaldpdf.font.PdfFont;
import org.skaldpdf.fonts.SkaldSans;
import org.skaldpdf.geom.PageSize;
import org.skaldpdf.geom.Rectangle;
import org.skaldpdf.layout.PageNumbering;
import org.skaldpdf.layout.Style;
import org.skaldpdf.layout.element.AreaBreak;
import org.skaldpdf.layout.element.Cell;
import org.skaldpdf.layout.element.Div;
import org.skaldpdf.layout.element.Image;
import org.skaldpdf.layout.element.LayoutElement;
import org.skaldpdf.layout.element.LineSeparator;
import org.skaldpdf.layout.element.ListBlock;
import org.skaldpdf.layout.element.Paragraph;
import org.skaldpdf.layout.element.Table;
import org.skaldpdf.layout.properties.HorizontalAlignment;
import org.skaldpdf.layout.properties.OverflowWrap;
import org.skaldpdf.layout.properties.TextAlignment;
import org.skaldpdf.layout.properties.UnitValue;
import org.skaldpdf.layout.properties.VerticalAlignment;
import org.skaldpdf.pdf.PdfDocument;
import org.skaldpdf.pdf.PdfPage;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.Function;

public final class LayoutEngine {
    private static final float DEFAULT_LEADING = 1.35f;
    private static final float MINIMUM_LINE_HEIGHT = 1f;

    private final PdfDocument document;
    private PageSize pageSize;
    private final float topMargin;
    private final float rightMargin;
    private final float bottomMargin;
    private final float leftMargin;
    private final float headerHeight;
    private final float firstHeaderHeight;
    private final float footerHeight;
    private final TextContext defaultText;
    private PdfPage page;
    private float cursorTop;
    private boolean allowPageBreaks = true;
    private @Nullable IdentityHashMap<Paragraph, ParagraphCache> paragraphCache;

    public LayoutEngine(PdfDocument document, PageSize pageSize, float topMargin, float rightMargin,
                        float bottomMargin, float leftMargin, PdfFont defaultFont, float defaultFontSize,
                        float headerHeight, float footerHeight, float firstHeaderHeight,
                        List<PdfFont> fallbacks) {
        this(document, pageSize, topMargin, rightMargin, bottomMargin, leftMargin,
            defaultFont, defaultFontSize, ColorConstants.INK, headerHeight, footerHeight, firstHeaderHeight, fallbacks);
    }

    private LayoutEngine(PdfDocument document, PageSize pageSize, float topMargin, float rightMargin,
                         float bottomMargin, float leftMargin, PdfFont defaultFont, float defaultFontSize,
                         Color defaultColor, float headerHeight, float footerHeight, float firstHeaderHeight,
                         List<PdfFont> fallbacks) {
        this.document = document;
        this.pageSize = pageSize;
        this.topMargin = topMargin;
        this.rightMargin = rightMargin;
        this.bottomMargin = bottomMargin;
        this.leftMargin = leftMargin;
        this.headerHeight = headerHeight;
        this.firstHeaderHeight = firstHeaderHeight;
        this.footerHeight = footerHeight;
        this.defaultText = new TextContext(
            defaultFont, defaultFontSize, defaultColor, TextAlignment.LEFT, DEFAULT_LEADING, false, false,
            OverflowWrap.NORMAL, List.copyOf(fallbacks)
        );
    }

    public void render(LayoutElement element, @Nullable LayoutElement next) {
        ensurePage();
        if (element.style().fixedPosition() != null) {
            renderFixed(element, element.style().fixedPosition(), 1f);
            return;
        }
        if (element.style().keepWithNext() && next != null) {
            var required = estimate(element, contentWidth(), defaultText)
                + estimate(next, contentWidth(), defaultText);
            if (required > remainingHeight() && required <= contentHeight()) {
                newPage();
            }
        }
        renderFlow(element, defaultText, leftMargin, contentWidth());
    }

    public void finishPages(@Nullable Function<PageNumbering, LayoutElement> header,
                            @Nullable Function<PageNumbering, LayoutElement> firstHeader,
                            @Nullable Function<PageNumbering, LayoutElement> footer,
                            @Nullable String watermark) {
        var count = document.getNumberOfPages();
        if (count == 0) {
            return;
        }
        var previousBreaks = allowPageBreaks;
        allowPageBreaks = false;
        try {
            for (int pageNumber = 1; pageNumber <= count; pageNumber++) {
                var numbering = new PageNumbering(pageNumber, count);
                var target = document.getPage(pageNumber);
                if (watermark != null) {
                    paintWatermark(target, watermark);
                }
                var pageContentWidth = Math.max(1f, target.getPageSize().getWidth() - leftMargin - rightMargin);
                var chrome = pageNumber == 1 && firstHeader != null ? firstHeader : header;
                var band = pageNumber == 1 && firstHeaderHeight > 0 ? firstHeaderHeight : headerHeight;
                if (chrome != null && band > 0) {
                    var element = chrome.apply(numbering);
                    if (element != null) {
                        var estimated = Math.min(band,
                            Math.max(8f, estimate(element, pageContentWidth, defaultText)));
                        renderFixedOnPage(element, target, leftMargin,
                            target.getPageSize().getHeight() - topMargin - estimated, pageContentWidth, 1f);
                    }
                }
                if (footer != null && footerHeight > 0) {
                    var element = footer.apply(numbering);
                    if (element != null) {
                        renderFixedOnPage(element, target, leftMargin, bottomMargin, pageContentWidth, 1f);
                    }
                }
            }
        } finally {
            allowPageBreaks = previousBreaks;
        }
    }

    private void paintWatermark(PdfPage target, String watermark) {
        var previous = page;
        page = target;
        try {
            var box = target.getPageSize();
            PdfDrawing.text(document, target, watermark, defaultText.font(), 54f, ColorConstants.MUTED,
                0, box.getHeight() / 2f, box.getWidth(), TextAlignment.CENTER,
                (float) Math.toRadians(32), 0.18f);
        } finally {
            page = previous;
        }
    }

    public static void renderOverlay(PdfDocument document, PdfPage page, Rectangle bounds, LayoutElement element,
                                     float opacity, PdfFont defaultFont, float defaultFontSize, Color defaultColor) {
        var engine = new LayoutEngine(document, page.getPageSize(), 0, 0, 0, 0,
            defaultFont, defaultFontSize, defaultColor, 0, 0, 0, List.of());
        engine.page = page;
        engine.cursorTop = bounds.getTop();
        engine.allowPageBreaks = false;
        var fixed = element.style().fixedPosition();
        if (fixed == null) {
            fixed = new Style.FixedPosition(0, bounds.getLeft(), bounds.getBottom(), bounds.getWidth());
        }
        engine.renderFixedOnPage(element, page, fixed.x(), fixed.y(), fixed.width(), opacity);
    }

    private void renderFlow(LayoutElement element, TextContext inherited, float x, float availableWidth) {
        switch (element) {
            case AreaBreak areaBreak -> {
                if (!allowPageBreaks) {
                    break;
                }
                if (areaBreak.nextPageSize() != null) {
                    var next = areaBreak.nextPageSize();
                    if (topMargin + headerHeight + bottomMargin + footerHeight >= next.getHeight()
                        || leftMargin + rightMargin >= next.getWidth()) {
                        throw new IllegalArgumentException(
                            "Margins, header, and footer must leave a positive page content area");
                    }
                    pageSize = next;
                }
                newPage();
            }
            case Paragraph paragraph -> renderFlowParagraph(paragraph, inherited, x, availableWidth);
            case Table table -> renderFlowTable(table, inherited, x, availableWidth);
            case Image image -> renderFlowImage(image, x, availableWidth);
            case LineSeparator separator -> renderFlowLine(separator, x, availableWidth);
            case Div div -> renderFlowDiv(div, inherited, x, availableWidth);
            case ListBlock list -> renderFlowList(list, inherited, x, availableWidth);
            default -> throw new IllegalArgumentException("Unsupported layout element: " + element.getClass().getName());
        }
    }

    private void renderFlowParagraph(Paragraph paragraph, TextContext inherited, float x, float availableWidth) {
        var style = paragraph.style();
        var blockWidth = resolveWidth(style.width(), availableWidth, availableWidth);
        blockWidth = Math.min(blockWidth, availableWidth - style.marginLeft() - style.marginRight());
        var blockX = alignedX(x + style.marginLeft(), availableWidth - style.marginLeft() - style.marginRight(),
            blockWidth, style.horizontalAlignment(HorizontalAlignment.LEFT));
        var contentWidth = Math.max(1f, blockWidth - style.paddingLeft() - style.paddingRight());
        var context = resolveTextContext(style, inherited);
        var layout = layoutParagraph(paragraph, contentWidth, context);
        var blockHeight = Math.max(floatOr(style.height(), 0),
            layout.height() + style.paddingTop() + style.paddingBottom());
        var required = style.marginTop() + blockHeight + style.marginBottom();
        if (allowPageBreaks && required > remainingHeight()) {
            if ((style.keepTogether() || layout.lines().size() <= 1) && required <= contentHeight()) {
                if (cursorTop < pageSize.getHeight() - topInset()) {
                    newPage();
                }
            } else {
                renderParagraphFragments(layout, style, blockX, contentWidth, context);
                return;
            }
        }
        var top = cursorTop - style.marginTop();
        drawBlockDecoration(style, blockX, top - blockHeight, blockWidth, blockHeight, 1f);
        renderLines(layout, blockX + style.paddingLeft(), top - style.paddingTop(), contentWidth,
            context.textAlignment(), 1f);
        annotate(style, blockX, top - blockHeight, blockWidth, blockHeight);
        cursorTop = top - blockHeight - style.marginBottom();
    }

    private void renderParagraphFragments(ParagraphLayout layout, Style style, float blockX,
                                          float contentWidth, TextContext context) {
        var lineIndex = 0;
        var firstFragment = true;
        while (lineIndex < layout.lines().size()) {
            var topMarginForFragment = firstFragment ? style.marginTop() : 0f;
            var available = remainingHeight() - topMarginForFragment - style.paddingTop() - style.paddingBottom();
            if (available <= 0 && cursorTop < pageSize.getHeight() - topInset()) {
                newPage();
                continue;
            }
            var end = lineIndex;
            var lineHeight = 0f;
            while (end < layout.lines().size()
                && lineHeight + layout.lines().get(end).height() <= available) {
                lineHeight += layout.lines().get(end).height();
                end++;
            }
            if (end == lineIndex) {
                if (cursorTop < pageSize.getHeight() - topInset()) {
                    newPage();
                    continue;
                }
                throw new IllegalArgumentException("A paragraph line is taller than the page content area");
            }
            var leftover = layout.lines().size() - end;
            var fragmentLines = end - lineIndex;
            if (leftover == 1 && fragmentLines >= 2) {
                end--;
                lineHeight -= layout.lines().get(end).height();
                leftover++;
                fragmentLines--;
            }
            if (fragmentLines == 1 && leftover >= 1 && firstFragment
                && remainingHeight() < contentHeight() - 1f
                && cursorTop < pageSize.getHeight() - topInset()) {
                newPage();
                continue;
            }
            var lastFragment = end == layout.lines().size();
            var bottomMarginForFragment = lastFragment ? style.marginBottom() : 0f;
            var fragmentHeight = style.paddingTop() + lineHeight + style.paddingBottom();
            var top = cursorTop - topMarginForFragment;
            drawBlockDecoration(style, blockX, top - fragmentHeight,
                contentWidth + style.paddingLeft() + style.paddingRight(), fragmentHeight, 1f);
            var fragment = new ParagraphLayout(List.copyOf(layout.lines().subList(lineIndex, end)), lineHeight);
            renderLines(fragment, blockX + style.paddingLeft(), top - style.paddingTop(),
                contentWidth, context.textAlignment(), 1f, lastFragment);
            annotate(style, blockX, top - fragmentHeight,
                contentWidth + style.paddingLeft() + style.paddingRight(), fragmentHeight, firstFragment);
            cursorTop = top - fragmentHeight - bottomMarginForFragment;
            lineIndex = end;
            firstFragment = false;
            if (!lastFragment) {
                newPage();
            }
        }
    }

    private void renderFlowImage(Image image, float x, float availableWidth) {
        var style = image.style();
        var contentArea = Math.max(1f, availableWidth - style.marginLeft() - style.marginRight());
        var fitted = fittedImageSize(image, contentArea);
        var width = fitted[0];
        var height = fitted[1];
        var required = style.marginTop() + height + style.marginBottom();
        if (required > remainingHeight() && cursorTop < pageSize.getHeight() - topInset()) {
            newPage();
        }
        var imageX = alignedX(x + style.marginLeft(), contentArea, width,
            style.horizontalAlignment(HorizontalAlignment.LEFT));
        var top = cursorTop - style.marginTop();
        PdfDrawing.image(document, page, image.source(), imageX, top - height, width, height);
        cursorTop = top - height - style.marginBottom();
    }

    private void renderFlowLine(LineSeparator separator, float x, float availableWidth) {
        var style = separator.style();
        var width = resolveWidth(style.width(), availableWidth, availableWidth);
        var top = cursorTop - style.marginTop();
        if (style.marginTop() + separator.line().lineWidth() + style.marginBottom() > remainingHeight()
            && cursorTop < pageSize.getHeight() - topInset()) {
            newPage();
            top = cursorTop - style.marginTop();
        }
        PdfDrawing.line(document, page, separator.line().color(), separator.line().lineWidth(), x, top,
            x + width, top);
        cursorTop = top - separator.line().lineWidth() - style.marginBottom();
    }

    private void renderFlowList(ListBlock list, TextContext inherited, float x, float availableWidth) {
        var style = list.style();
        var width = resolveWidth(style.width(), availableWidth, availableWidth - style.marginLeft() - style.marginRight());
        if (style.keepTogether()) {
            var estimated = estimate(list, width, inherited);
            if (estimated > remainingHeight() && estimated <= contentHeight()) {
                newPage();
            }
        }
        cursorTop -= style.marginTop() + style.paddingTop();
        var context = resolveTextContext(style, inherited);
        var childX = x + style.marginLeft() + style.paddingLeft();
        var markerWidth = list.markerColumnWidth();
        var childWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight() - markerWidth);
        var index = list.startAt();
        for (var item : list.items()) {
            var itemHeight = estimate(item, childWidth, context);
            if (itemHeight > remainingHeight() && cursorTop < pageSize.getHeight() - topInset()) {
                newPage();
            }
            var itemTop = cursorTop;
            drawListMarker(list.marker(), index++, childX, itemTop, markerWidth, context);
            renderFlow(item, context, childX + markerWidth, childWidth);
        }
        cursorTop -= style.paddingBottom() + style.marginBottom();
    }

    private void drawListMarker(ListBlock.Marker marker, int index, float x, float top, float width,
                                TextContext context) {
        var baseline = top - context.font().ascent(context.fontSize());
        switch (marker) {
            case DISC -> PdfDrawing.disc(document, page, context.color(),
                x + width - 6f, baseline + context.fontSize() * 0.32f, 1.7f);
            case DASH -> PdfDrawing.line(document, page, context.color(), 1f,
                x + 2f, baseline + context.fontSize() * 0.3f, x + width - 4f, baseline + context.fontSize() * 0.3f);
            case DECIMAL -> PdfDrawing.text(document, page, index + ".", context.font(), context.fontSize(),
                context.color(), x, baseline, width - 3f, TextAlignment.RIGHT, 0, 1f);
        }
    }

    private void renderFlowDiv(Div div, TextContext inherited, float x, float availableWidth) {
        var style = div.style();
        var width = resolveWidth(style.width(), availableWidth, availableWidth - style.marginLeft() - style.marginRight());
        var decorated = hasDecoration(style);
        var decorationHeight = 0f;
        // Only these two need the height up front; estimating plain nested containers repeats their whole layout.
        if (style.keepTogether() || decorated) {
            decorationHeight = estimateDivBox(div, width, inherited);
            var estimated = style.marginTop() + decorationHeight + style.marginBottom();
            if (estimated > remainingHeight() && estimated <= contentHeight()) {
                newPage();
            }
            if (decorated && decorationHeight > contentHeight()) {
                throw new IllegalArgumentException(
                    "A decorated flow Div must fit on one page; split the content into smaller Div elements");
            }
        }
        var top = cursorTop - style.marginTop();
        var decorationTop = top;
        drawBackground(style, x + style.marginLeft(), decorationTop - decorationHeight, width, decorationHeight, 1f);
        cursorTop = top - style.paddingTop();
        var childX = x + style.marginLeft() + style.paddingLeft();
        var childWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight());
        var context = resolveTextContext(style, inherited);
        for (var child : div.children()) {
            renderFlow(child, context, childX, childWidth);
        }
        cursorTop -= style.paddingBottom();
        var renderedHeight = decorationTop - cursorTop;
        if (!Float.isNaN(style.height())) {
            renderedHeight = Math.max(renderedHeight, style.height());
            cursorTop = decorationTop - renderedHeight;
        }
        PdfDrawing.borders(document, page, style.borderTop(), style.borderRight(), style.borderBottom(),
            style.borderLeft(), x + style.marginLeft(), decorationTop - renderedHeight, width, renderedHeight,
            style.borderRadius());
        annotate(style, x + style.marginLeft(), decorationTop - renderedHeight, width, renderedHeight);
        cursorTop -= style.marginBottom();
    }

    private static boolean hasDecoration(Style style) {
        return style.backgroundColor() != null || style.backgroundGradient() != null
            || style.borderTop() != null || style.borderRight() != null
            || style.borderBottom() != null || style.borderLeft() != null;
    }

    private void renderFlowTable(Table table, TextContext inherited, float x, float availableWidth) {
        var ownsCache = paragraphCache == null;
        if (ownsCache) {
            var expected = table.cells().size() + table.headerCells().size() + table.footerCells().size();
            paragraphCache = new IdentityHashMap<>(Math.max(16, expected));
        }
        try {
            renderFlowTableBody(table, inherited, x, availableWidth);
        } finally {
            if (ownsCache) {
                paragraphCache = null;
            }
        }
    }

    private void renderFlowTableBody(Table table, TextContext inherited, float x, float availableWidth) {
        var style = table.style();
        if (style.keepTogether()) {
            var estimated = estimate(table, availableWidth, inherited);
            if (estimated > remainingHeight() && estimated <= contentHeight()) {
                newPage();
            }
        }
        var tableWidth = resolveWidth(style.width(), availableWidth,
            availableWidth - style.marginLeft() - style.marginRight());
        var tableX = alignedX(x + style.marginLeft(), availableWidth - style.marginLeft() - style.marginRight(),
            tableWidth, style.horizontalAlignment(HorizontalAlignment.LEFT));
        var context = resolveTextContext(style, inherited);
        var headerRows = rows(table.headerCells(), table.numberOfColumns());
        var bodyRows = rows(table.cells(), table.numberOfColumns());
        var footerRows = rows(table.footerCells(), table.numberOfColumns());
        var columnWidths = resolvedColumnWidths(table, tableWidth, context, headerRows, bodyRows, footerRows);
        var headerHeights = rowHeights(headerRows, columnWidths, context);
        var bodyHeights = rowHeights(bodyRows, columnWidths, context);
        var footerHeights = rowHeights(footerRows, columnWidths, context);
        cursorTop -= style.marginTop();
        var headerHeight = sum(headerHeights, 0, headerHeights.length);
        var footerHeight = sum(footerHeights, 0, footerHeights.length);
        if (allowPageBreaks
            && (bodyRows.isEmpty()
                ? headerHeight + footerHeight > contentHeight()
                : headerHeight + footerHeight >= contentHeight())) {
            throw new IllegalArgumentException("Table headers and footers are taller than the page content area");
        }
        if (!headerRows.isEmpty()) {
            var firstRowNeeded = bodyRows.isEmpty()
                ? footerHeight
                : rowSpanBlockHeight(bodyRows.getFirst(), 0, bodyHeights) + footerHeight;
            var initialRequired = headerHeight + firstRowNeeded;
            var noRoomForBody = bodyRows.isEmpty()
                ? headerHeight > remainingHeight()
                : headerHeight + footerHeight >= remainingHeight();
            if (allowPageBreaks
                && (noRoomForBody
                    || (initialRequired > remainingHeight() && initialRequired <= contentHeight()))
                && cursorTop < pageSize.getHeight() - topInset()) {
                newPage();
            }
            renderRows(headerRows, headerHeights, columnWidths, tableX, context);
        }
        var hasRowsOnPage = false;
        for (int index = 0; index < bodyRows.size(); index++) {
            var row = bodyRows.get(index);
            var rowHeight = bodyHeights[index];
            var spanHeight = rowSpanBlockHeight(row, index, bodyHeights);
            var needed = spanHeight + footerHeight;
            if (allowPageBreaks
                && needed > remainingHeight()
                && needed <= contentHeight() - headerHeight
                && cursorTop < pageSize.getHeight() - topInset()) {
                if (hasRowsOnPage) {
                    renderRows(footerRows, footerHeights, columnWidths, tableX, context);
                }
                newPage();
                hasRowsOnPage = false;
                if (!headerRows.isEmpty()) {
                    renderRows(headerRows, headerHeights, columnWidths, tableX, context);
                }
            }
            if (!allowPageBreaks || rowHeight + footerHeight <= remainingHeight()) {
                renderRow(row, columnWidths, tableX, context, rowHeight, index, bodyHeights);
                hasRowsOnPage = true;
            } else {
                renderSplitRow(row, columnWidths, tableX, context, rowHeight,
                    headerRows, headerHeights, headerHeight, footerRows, footerHeights, footerHeight,
                    hasRowsOnPage);
                hasRowsOnPage = true;
            }
        }
        renderRows(footerRows, footerHeights, columnWidths, tableX, context);
        cursorTop -= style.marginBottom();
    }

    private void renderRows(List<Row> rows, float[] heights, float[] columnWidths, float x, TextContext context) {
        for (int index = 0; index < rows.size(); index++) {
            renderRow(rows.get(index), columnWidths, x, context, heights[index], index, heights);
        }
    }

    private void renderRow(Row row, float[] columnWidths, float tableX, TextContext inherited, float height,
                           int rowIndex, float[] rowHeights) {
        var bottom = cursorTop - height;
        for (var placed : row.cells()) {
            var cell = placed.cell();
            var cellX = tableX + sum(columnWidths, 0, placed.column());
            var cellWidth = sum(columnWidths, placed.column(), placed.column() + cell.columnSpan());
            var cellHeight = cell.rowSpan() <= 1 ? height
                : sum(rowHeights, rowIndex, Math.min(rowHeights.length, rowIndex + cell.rowSpan()));
            renderCell(cell, cellX, cursorTop - cellHeight, cellWidth, cellHeight, inherited);
        }
        cursorTop = bottom;
    }

    private void renderSplitRow(Row row, float[] columnWidths, float tableX, TextContext inherited,
                                float totalHeight, List<Row> headerRows, float[] headerHeights, float headerHeight,
                                List<Row> footerRows, float[] footerHeights, float footerHeight,
                                boolean hasRowsOnPage) {
        if (row.cells().stream().allMatch(placed -> paragraphOnly(placed.cell()))) {
            renderParagraphSplitRow(row, columnWidths, tableX, inherited,
                headerRows, headerHeights, headerHeight, footerRows, footerHeights, footerHeight, hasRowsOnPage);
            return;
        }
        var consumed = 0f;
        while (consumed < totalHeight - 0.01f) {
            if (allowPageBreaks && remainingHeight() - footerHeight <= 0.01f) {
                if (hasRowsOnPage && !footerRows.isEmpty()) {
                    renderRows(footerRows, footerHeights, columnWidths, tableX, inherited);
                }
                newPage();
                hasRowsOnPage = false;
                if (!headerRows.isEmpty()) {
                    renderRows(headerRows, headerHeights, columnWidths, tableX, inherited);
                }
                if (remainingHeight() - footerHeight <= 0.01f) {
                    throw new IllegalArgumentException(
                        "Table headers and footers are taller than the page content area");
                }
            }
            var remainingRowHeight = totalHeight - consumed;
            var available = allowPageBreaks ? remainingHeight() - footerHeight : remainingRowHeight;
            var chunkHeight = Math.min(remainingRowHeight, available);
            var bottom = cursorTop - chunkHeight;
            for (var placed : row.cells()) {
                var cell = placed.cell();
                var cellX = tableX + sum(columnWidths, 0, placed.column());
                var cellWidth = sum(columnWidths, placed.column(), placed.column() + cell.columnSpan());
                renderCellDecoration(cell, cellX, bottom, cellWidth, chunkHeight);
                PdfDrawing.beginClip(document, page, cellX, bottom, cellWidth, chunkHeight);
                renderCellContent(cell, cellX, cursorTop + consumed - totalHeight, cellWidth,
                    totalHeight, inherited);
                PdfDrawing.endGraphicsState(document, page);
            }
            cursorTop = bottom;
            consumed = chunkHeight >= remainingRowHeight ? totalHeight : consumed + chunkHeight;
            hasRowsOnPage = true;
            if (consumed < totalHeight - 0.01f) {
                if (!allowPageBreaks) {
                    break;
                }
                if (!footerRows.isEmpty()) {
                    renderRows(footerRows, footerHeights, columnWidths, tableX, inherited);
                }
                newPage();
                hasRowsOnPage = false;
                if (!headerRows.isEmpty()) {
                    renderRows(headerRows, headerHeights, columnWidths, tableX, inherited);
                }
                if (remainingHeight() - footerHeight <= 0.01f) {
                    throw new IllegalArgumentException(
                        "Table headers and footers are taller than the page content area");
                }
            }
        }
    }

    private void renderParagraphSplitRow(Row row, float[] columnWidths, float tableX, TextContext inherited,
                                         List<Row> headerRows, float[] headerHeights, float headerHeight,
                                         List<Row> footerRows, float[] footerHeights, float footerHeight,
                                         boolean hasRowsOnPage) {
        var cells = new ArrayList<SplitCell>(row.cells().size());
        for (var placed : row.cells()) {
            var cell = placed.cell();
            var cellX = tableX + sum(columnWidths, 0, placed.column());
            var cellWidth = sum(columnWidths, placed.column(), placed.column() + cell.columnSpan());
            cells.add(prepareSplitCell(cell, cellX, cellWidth, inherited));
        }
        var firstFragment = true;
        var freshPage = false;
        while (firstFragment || hasRemainingLines(cells)) {
            if (allowPageBreaks && remainingHeight() - footerHeight <= 0) {
                if (hasRowsOnPage && !footerRows.isEmpty()) {
                    renderRows(footerRows, footerHeights, columnWidths, tableX, inherited);
                }
                newPage();
                hasRowsOnPage = false;
                if (!headerRows.isEmpty()) {
                    renderRows(headerRows, headerHeights, columnWidths, tableX, inherited);
                }
                if (remainingHeight() - footerHeight <= 0) {
                    throw new IllegalArgumentException(
                        "Table headers and footers are taller than the page content area");
                }
                freshPage = true;
            }
            var available = allowPageBreaks ? remainingHeight() - footerHeight : Float.POSITIVE_INFINITY;
            var endIndices = new int[cells.size()];
            var usedHeights = new float[cells.size()];
            var anyRemaining = false;
            var anyLineFits = false;
            for (int index = 0; index < cells.size(); index++) {
                var cell = cells.get(index);
                var start = cell.nextLine;
                if (start >= cell.lines.size()) {
                    endIndices[index] = start;
                    usedHeights[index] = firstFragment ? cell.trailingSpace : 0f;
                    continue;
                }
                anyRemaining = true;
                var lineIndex = start;
                var used = 0f;
                while (lineIndex < cell.lines.size()) {
                    var splitLine = cell.lines.get(lineIndex);
                    var gap = lineIndex == start
                        ? (start == 0 ? splitLine.gapBefore() : cell.continuationTopPadding)
                        : splitLine.gapBefore();
                    var nextUsed = used + gap + splitLine.line().height();
                    if (nextUsed > available + 0.01f) {
                        break;
                    }
                    used = nextUsed;
                    lineIndex++;
                }
                if (lineIndex > start) {
                    anyLineFits = true;
                }
                endIndices[index] = lineIndex;
                usedHeights[index] = used;
            }
            if (anyRemaining && !anyLineFits) {
                var pageCanGainRoom = cursorTop < pageSize.getHeight() - topInset() - headerHeight - 0.01f
                    || (document.getNumberOfPages() == 1 && firstHeaderHeight > this.headerHeight);
                if (allowPageBreaks && !freshPage && pageCanGainRoom) {
                    if (hasRowsOnPage && !footerRows.isEmpty()) {
                        renderRows(footerRows, footerHeights, columnWidths, tableX, inherited);
                    }
                    newPage();
                    hasRowsOnPage = false;
                    if (!headerRows.isEmpty()) {
                        renderRows(headerRows, headerHeights, columnWidths, tableX, inherited);
                    }
                    if (remainingHeight() - footerHeight <= 0) {
                        throw new IllegalArgumentException(
                            "Table headers and footers are taller than the page content area");
                    }
                    freshPage = true;
                    continue;
                }
                for (int index = 0; index < cells.size(); index++) {
                    var cell = cells.get(index);
                    if (cell.nextLine < cell.lines.size()) {
                        var splitLine = cell.lines.get(cell.nextLine);
                        var gap = cell.nextLine == 0 ? splitLine.gapBefore() : cell.continuationTopPadding;
                        endIndices[index] = cell.nextLine + 1;
                        usedHeights[index] = gap + splitLine.line().height();
                    }
                }
            }
            var chunkHeight = 0f;
            for (int index = 0; index < cells.size(); index++) {
                var cell = cells.get(index);
                var height = usedHeights[index];
                if (endIndices[index] == cell.lines.size()
                    && (cell.nextLine < cell.lines.size() || firstFragment)) {
                    height += cell.trailingSpace;
                }
                chunkHeight = Math.max(chunkHeight, height);
            }
            if ((anyLineFits || !anyRemaining) && Float.isFinite(available)) {
                chunkHeight = Math.min(chunkHeight, available);
            }
            chunkHeight = Math.max(1f, chunkHeight);
            var chunkTop = cursorTop;
            var bottom = chunkTop - chunkHeight;
            for (int index = 0; index < cells.size(); index++) {
                var cell = cells.get(index);
                renderCellDecoration(cell.cell, cell.x, bottom, cell.width, chunkHeight);
                var y = chunkTop;
                for (int lineIndex = cell.nextLine; lineIndex < endIndices[index]; lineIndex++) {
                    var splitLine = cell.lines.get(lineIndex);
                    var gap = lineIndex == cell.nextLine
                        ? (cell.nextLine == 0 ? splitLine.gapBefore() : cell.continuationTopPadding)
                        : splitLine.gapBefore();
                    y -= gap;
                    renderLine(splitLine.line(), splitLine.lastLineOfParagraph(),
                        cell.x + splitLine.leftInset(), y, splitLine.paragraphWidth(),
                        splitLine.alignment(), 1f);
                    y -= splitLine.line().height();
                }
                cell.nextLine = endIndices[index];
            }
            cursorTop = bottom;
            firstFragment = false;
            hasRowsOnPage = true;
            freshPage = false;
            if (hasRemainingLines(cells)) {
                if (!allowPageBreaks) {
                    break;
                }
                if (!footerRows.isEmpty()) {
                    renderRows(footerRows, footerHeights, columnWidths, tableX, inherited);
                }
                newPage();
                hasRowsOnPage = false;
                if (!headerRows.isEmpty()) {
                    renderRows(headerRows, headerHeights, columnWidths, tableX, inherited);
                }
                if (remainingHeight() - footerHeight <= 0) {
                    throw new IllegalArgumentException(
                        "Table headers and footers are taller than the page content area");
                }
                freshPage = true;
            }
        }
    }

    private SplitCell prepareSplitCell(Cell cell, float x, float width, TextContext inherited) {
        var style = cell.style();
        var context = resolveTextContext(style, inherited);
        var innerWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight());
        var lines = new ArrayList<SplitCellLine>();
        var pendingGap = style.paddingTop();
        for (var child : cell.children()) {
            if (!(child instanceof Paragraph paragraph)) {
                continue;
            }
            var childStyle = paragraph.style();
            pendingGap += childStyle.marginTop();
            var paragraphContext = resolveTextContext(childStyle, context);
            var paragraphWidth = Math.max(1f, innerWidth - childStyle.marginLeft() - childStyle.marginRight());
            var layout = layoutParagraph(paragraph, paragraphWidth, paragraphContext);
            var leftInset = style.paddingLeft() + childStyle.marginLeft();
            var paragraphLines = layout.lines();
            for (int lineIndex = 0; lineIndex < paragraphLines.size(); lineIndex++) {
                lines.add(new SplitCellLine(paragraphLines.get(lineIndex), lineIndex == paragraphLines.size() - 1,
                    leftInset, paragraphWidth, paragraphContext.textAlignment(), pendingGap));
                pendingGap = 0f;
            }
            pendingGap += childStyle.marginBottom();
        }
        var trailingSpace = pendingGap + style.paddingBottom() + verticalBorderSpace(style);
        return new SplitCell(cell, x, width, style.paddingTop(), trailingSpace, List.copyOf(lines));
    }

    private static boolean hasRemainingLines(List<SplitCell> cells) {
        for (var cell : cells) {
            if (cell.nextLine < cell.lines.size()) {
                return true;
            }
        }
        return false;
    }

    private void renderCell(Cell cell, float x, float bottom, float width, float height, TextContext inherited) {
        renderCellDecoration(cell, x, bottom, width, height);
        renderCellContent(cell, x, bottom, width, height, inherited);
    }

    private void renderCellDecoration(Cell cell, float x, float bottom, float width, float height) {
        var style = cell.style();
        drawBackground(style, x, bottom, width, height, 1f);
        PdfDrawing.borders(document, page, style.borderTop(), style.borderRight(), style.borderBottom(),
            style.borderLeft(), x, bottom, width, height, style.borderRadius());
    }

    private void renderCellContent(Cell cell, float x, float bottom, float width, float height,
                                   TextContext inherited) {
        var style = cell.style();
        var context = resolveTextContext(style, inherited);
        var innerWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight());
        var top = switch (style.verticalAlignment(VerticalAlignment.TOP)) {
            case TOP -> bottom + height - style.paddingTop();
            case MIDDLE -> bottom + (height + cellContentHeight(cell, innerWidth, context)) / 2f;
            case BOTTOM -> bottom + style.paddingBottom() + cellContentHeight(cell, innerWidth, context);
        };
        for (var child : cell.children()) {
            switch (child) {
                case Paragraph paragraph -> {
                    var childStyle = paragraph.style();
                    top -= childStyle.marginTop();
                    var paragraphContext = resolveTextContext(childStyle, context);
                    var paragraphWidth = Math.max(1f, innerWidth - childStyle.marginLeft() - childStyle.marginRight());
                    var layout = layoutParagraph(paragraph, paragraphWidth, paragraphContext);
                    renderLines(layout, x + style.paddingLeft() + childStyle.marginLeft(), top,
                        paragraphWidth, paragraphContext.textAlignment(), 1f);
                    top -= layout.height() + childStyle.marginBottom();
                }
                case Image image -> {
                    var imageWidth = Math.min(image.getImageScaledWidth(), innerWidth);
                    var scale = imageWidth / image.getImageScaledWidth();
                    var imageHeight = image.getImageScaledHeight() * scale;
                    PdfDrawing.image(document, page, image.source(), x + style.paddingLeft(), top - imageHeight,
                        imageWidth, imageHeight);
                    top -= imageHeight;
                }
                case LineSeparator separator -> {
                    PdfDrawing.line(document, page, separator.line().color(), separator.line().lineWidth(),
                        x + style.paddingLeft(), top, x + width - style.paddingRight(), top);
                    top -= separator.line().lineWidth();
                }
                case Div div -> top = renderNested(div, context, x + style.paddingLeft(), top, innerWidth);
                case Table nested -> top = renderNested(nested, context, x + style.paddingLeft(), top, innerWidth);
                case ListBlock list -> top = renderNested(list, context, x + style.paddingLeft(), top, innerWidth);
                default -> throw new IllegalArgumentException("Unsupported cell child: " + child.getClass().getName());
            }
        }
    }

    private static boolean paragraphOnly(Cell cell) {
        if (cell.children().isEmpty()) {
            return true;
        }
        for (var child : cell.children()) {
            if (!(child instanceof Paragraph)) {
                return false;
            }
        }
        return true;
    }

    private float estimate(LayoutElement element, float width, TextContext inherited) {
        var style = element.style();
        return switch (element) {
            case Paragraph paragraph -> {
                var blockWidth = resolveWidth(style.width(), width, width);
                blockWidth = Math.min(blockWidth, width - style.marginLeft() - style.marginRight());
                var innerWidth = Math.max(1f, blockWidth - style.paddingLeft() - style.paddingRight());
                var layout = layoutParagraph(paragraph, innerWidth, resolveTextContext(style, inherited));
                var blockHeight = Math.max(floatOr(style.height(), 0),
                    layout.height() + style.paddingTop() + style.paddingBottom());
                yield style.marginTop() + blockHeight + style.marginBottom();
            }
            case Image image -> {
                var fitted = fittedImageSize(image, width - style.marginLeft() - style.marginRight());
                yield style.marginTop() + fitted[1] + style.marginBottom();
            }
            case LineSeparator separator -> style.marginTop() + separator.line().lineWidth() + style.marginBottom();
            case ListBlock list -> {
                var childWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight()
                    - list.markerColumnWidth());
                var context = resolveTextContext(style, inherited);
                var height = style.marginTop() + style.paddingTop() + style.paddingBottom() + style.marginBottom();
                for (var item : list.items()) {
                    height += estimate(item, childWidth, context);
                }
                yield height;
            }
            case Div div -> {
                var boxWidth = Math.max(1f, resolveWidth(style.width(), width,
                    width - style.marginLeft() - style.marginRight()));
                yield style.marginTop() + estimateDivBox(div, boxWidth, inherited) + style.marginBottom();
            }
            case Table table -> {
                var tableWidth = resolveWidth(style.width(), width, width);
                var context = resolveTextContext(style, inherited);
                var headerRows = rows(table.headerCells(), table.numberOfColumns());
                var bodyRows = rows(table.cells(), table.numberOfColumns());
                var footerRows = rows(table.footerCells(), table.numberOfColumns());
                var columns = resolvedColumnWidths(table, tableWidth, context, headerRows, bodyRows, footerRows);
                yield style.marginTop()
                    + sum(rowHeights(headerRows, columns, context))
                    + sum(rowHeights(bodyRows, columns, context))
                    + sum(rowHeights(footerRows, columns, context))
                    + style.marginBottom();
            }
            case AreaBreak ignored -> 0f;
            default -> 0f;
        };
    }

    private float estimateDivBox(Div div, float boxWidth, TextContext inherited) {
        var style = div.style();
        var childWidth = Math.max(1f, boxWidth - style.paddingLeft() - style.paddingRight());
        var context = resolveTextContext(style, inherited);
        var height = style.paddingTop() + style.paddingBottom();
        for (var child : div.children()) {
            height += estimate(child, childWidth, context);
        }
        return Float.isNaN(style.height()) ? height : Math.max(height, style.height());
    }

    private float[] rowHeights(List<Row> rows, float[] columnWidths, TextContext inherited) {
        var heights = new float[rows.size()];
        for (int index = 0; index < rows.size(); index++) {
            var height = 0f;
            for (var placed : rows.get(index).cells()) {
                if (placed.cell().rowSpan() > 1) {
                    continue;
                }
                var width = sum(columnWidths, placed.column(), placed.column() + placed.cell().columnSpan());
                height = Math.max(height, measureCell(placed.cell(), width, inherited));
            }
            heights[index] = Math.max(1f, height);
        }
        for (int index = 0; index < rows.size(); index++) {
            for (var placed : rows.get(index).cells()) {
                var span = Math.min(placed.cell().rowSpan(), rows.size() - index);
                if (span <= 1) {
                    continue;
                }
                var width = sum(columnWidths, placed.column(), placed.column() + placed.cell().columnSpan());
                var needed = measureCell(placed.cell(), width, inherited);
                var actual = sum(heights, index, index + span);
                if (needed > actual) {
                    heights[index + span - 1] += needed - actual;
                }
            }
        }
        return heights;
    }

    private static float rowSpanBlockHeight(Row row, int rowIndex, float[] heights) {
        var height = heights[rowIndex];
        for (var placed : row.cells()) {
            var span = Math.min(placed.cell().rowSpan(), heights.length - rowIndex);
            height = Math.max(height, sum(heights, rowIndex, rowIndex + span));
        }
        return height;
    }

    private static float sum(float[] values) {
        return sum(values, 0, values.length);
    }

    private float measureCell(Cell cell, float width, TextContext inherited) {
        var style = cell.style();
        var innerWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight());
        var content = cellContentHeight(cell, innerWidth, resolveTextContext(style, inherited));
        return Math.max(floatOr(style.height(), 0),
            style.paddingTop() + content + style.paddingBottom() + verticalBorderSpace(style));
    }

    private static float verticalBorderSpace(Style style) {
        return borderWidth(style.borderTop()) + borderWidth(style.borderBottom());
    }

    private static float horizontalBorderSpace(Style style) {
        return borderWidth(style.borderLeft()) + borderWidth(style.borderRight());
    }

    private static float borderWidth(org.skaldpdf.layout.borders.Border border) {
        return border != null && border.visible() ? border.width() : 0f;
    }

    private float cellContentHeight(Cell cell, float innerWidth, TextContext context) {
        var height = 0f;
        for (var child : cell.children()) {
            height += estimate(child, innerWidth, context);
        }
        return height;
    }

    private ParagraphLayout layoutParagraph(Paragraph paragraph, float width, TextContext paragraphContext) {
        var widthBits = Float.floatToIntBits(width);
        ParagraphCache entry = null;
        if (paragraphCache != null) {
            entry = paragraphCache.computeIfAbsent(paragraph, ignored -> new ParagraphCache());
            if (entry.layout != null && entry.layoutWidthBits == widthBits
                && paragraphContext.equals(entry.layoutContext)) {
                return entry.layout;
            }
        }
        var overflowWrap = paragraphContext.overflowWrap();
        var tokens = tokens(paragraph, paragraphContext);
        var lines = new ArrayList<TextLine>();
        var builder = new LineBuilder();
        for (var token : tokens) {
            if ("\n".equals(token.value())) {
                lines.add(builder.finish(paragraphContext, true));
                builder = new LineBuilder();
                continue;
            }
            var tokenWidth = token.width();
            if (!builder.empty() && builder.width() + tokenWidth > width && !token.value().isBlank()) {
                builder.trimTrailingWhitespace();
                lines.add(builder.finish(paragraphContext, false));
                builder = new LineBuilder();
            }
            if (overflowWrap == OverflowWrap.ANYWHERE && !token.value().isBlank() && tokenWidth > width) {
                builder = addByCodePoint(token, width, paragraphContext, lines, builder);
                continue;
            }
            if (!builder.empty() || !token.value().isBlank()) {
                builder.add(token, tokenWidth);
            }
        }
        if (!builder.empty() || lines.isEmpty()) {
            lines.add(builder.finish(paragraphContext, false));
        }
        var height = 0f;
        for (var line : lines) {
            height += line.height();
        }
        var result = new ParagraphLayout(List.copyOf(lines), height);
        if (entry != null) {
            entry.layoutContext = paragraphContext;
            entry.layoutWidthBits = widthBits;
            entry.layout = result;
        }
        return result;
    }

    private static LineBuilder addByCodePoint(ResolvedText token, float width, TextContext inherited,
                                              List<TextLine> lines, LineBuilder builder) {
        var value = token.value();
        var sliceStart = 0;
        var sliceWidth = 0f;
        for (int offset = 0; offset < value.length();) {
            var codePoint = value.codePointAt(offset);
            var charCount = Character.charCount(codePoint);
            var characterWidth = token.font().getWidth(codePoint, token.fontSize());
            if ((!builder.empty() || offset > sliceStart) && builder.width() + sliceWidth + characterWidth > width) {
                if (offset > sliceStart) {
                    var slice = value.substring(sliceStart, offset);
                    builder.add(new ResolvedText(slice, token.font(), token.fontSize(), token.color(),
                        sliceWidth, token.underline(), token.strikethrough()), sliceWidth);
                } else {
                    builder.trimTrailingWhitespace();
                }
                lines.add(builder.finish(inherited, false));
                builder = new LineBuilder();
                sliceStart = offset;
                sliceWidth = 0f;
            }
            sliceWidth += characterWidth;
            offset += charCount;
        }
        if (sliceStart < value.length()) {
            var slice = value.substring(sliceStart);
            builder.add(new ResolvedText(slice, token.font(), token.fontSize(), token.color(),
                sliceWidth, token.underline(), token.strikethrough()), sliceWidth);
        }
        return builder;
    }

    private List<ResolvedText> tokens(Paragraph paragraph, TextContext paragraphContext) {
        ParagraphCache entry = null;
        if (paragraphCache != null) {
            entry = paragraphCache.computeIfAbsent(paragraph, ignored -> new ParagraphCache());
            if (entry.tokens != null && paragraphContext.equals(entry.tokensContext)) {
                return entry.tokens;
            }
        }
        var result = new ArrayList<ResolvedText>();
        for (var run : paragraph.textRuns()) {
            var context = resolveTextContext(run.style(), paragraphContext);
            var current = new StringBuilder();
            var whitespace = false;
            PdfFont tokenFont = context.font();
            var value = run.value();
            for (int offset = 0; offset < value.length();) {
                var codePoint = value.codePointAt(offset);
                offset += Character.charCount(codePoint);
                if (codePoint == '\r') {
                    if (offset < value.length() && value.charAt(offset) == '\n') {
                        offset++;
                    }
                    flushToken(result, current, tokenFont, context);
                    result.add(new ResolvedText("\n", context.font(), context.fontSize(), context.color(), 0f, false, false));
                    whitespace = false;
                    tokenFont = context.font();
                    continue;
                }
                if (codePoint == '\n') {
                    flushToken(result, current, tokenFont, context);
                    result.add(new ResolvedText("\n", context.font(), context.fontSize(), context.color(), 0f, false, false));
                    whitespace = false;
                    tokenFont = context.font();
                    continue;
                }
                if (codePoint == '\u200B') {
                    flushToken(result, current, tokenFont, context);
                    whitespace = false;
                    tokenFont = context.font();
                    continue;
                }
                var font = resolveFont(codePoint, context);
                var nextWhitespace = Character.isWhitespace(codePoint);
                if (current.length() > 0 && (nextWhitespace != whitespace || font != tokenFont)) {
                    flushToken(result, current, tokenFont, context);
                }
                whitespace = nextWhitespace;
                tokenFont = font;
                current.appendCodePoint(codePoint);
            }
            flushToken(result, current, tokenFont, context);
        }
        if (entry != null) {
            entry.tokensContext = paragraphContext;
            entry.tokens = result;
        }
        return result;
    }

    private static void flushToken(List<ResolvedText> target, StringBuilder value, PdfFont font, TextContext context) {
        if (value.length() > 0) {
            var text = value.toString();
            target.add(new ResolvedText(text, font, context.fontSize(), context.color(),
                font.getWidth(text, context.fontSize()), context.underline(), context.strikethrough()));
            value.setLength(0);
        }
    }

    private void renderLines(ParagraphLayout layout, float x, float top, float width, TextAlignment alignment,
                             float opacity) {
        renderLines(layout, x, top, width, alignment, opacity, true);
    }

    private void renderLines(ParagraphLayout layout, float x, float top, float width, TextAlignment alignment,
                             float opacity, boolean endsParagraph) {
        var lineTop = top;
        for (int lineIndex = 0; lineIndex < layout.lines().size(); lineIndex++) {
            var line = layout.lines().get(lineIndex);
            var lastLine = endsParagraph && lineIndex == layout.lines().size() - 1;
            renderLine(line, lastLine, x, lineTop, width, alignment, opacity);
            lineTop -= line.height();
        }
    }

    private void renderLine(TextLine line, boolean lastLineOfParagraph, float x, float lineTop, float width,
                            TextAlignment alignment, float opacity) {
        var lastLine = lastLineOfParagraph || line.hardBreak();
        var justify = alignment == TextAlignment.JUSTIFY && !lastLine;
        var leftover = justify ? Math.max(0f, width - line.width()) : 0f;
        var gaps = justify ? Math.max(1, line.wordGaps()) : 1;
        var extra = leftover / gaps;
        var lineX = switch (alignment) {
            case LEFT, JUSTIFY -> x;
            case CENTER -> x + (width - line.width()) / 2f;
            case RIGHT -> x + width - line.width();
        };
        var fragmentX = lineX;
        for (var fragment : line.fragments()) {
            var baseline = lineTop - fragment.font().ascent(fragment.fontSize());
            PdfDrawing.text(document, page, fragment.value(), fragment.font(), fragment.fontSize(), fragment.color(),
                fragmentX, baseline, fragment.width(), TextAlignment.LEFT, 0, opacity);
            if (fragment.underline() && !fragment.value().isBlank()) {
                PdfDrawing.line(document, page, fragment.color(), Math.max(0.6f, fragment.fontSize() / 14f),
                    fragmentX, baseline - 1.2f, fragmentX + fragment.width(), baseline - 1.2f);
            }
            if (fragment.strikethrough() && !fragment.value().isBlank()) {
                var mid = baseline + fragment.fontSize() * 0.28f;
                PdfDrawing.line(document, page, fragment.color(), Math.max(0.6f, fragment.fontSize() / 16f),
                    fragmentX, mid, fragmentX + fragment.width(), mid);
            }
            fragmentX += fragment.width();
            if (justify && fragment.value().isBlank()) {
                fragmentX += extra;
            }
        }
    }

    private void renderFixed(LayoutElement element, Style.FixedPosition fixed, float opacity) {
        var targetPageNumber = fixed.pageNumber() <= 0 ? Math.max(1, document.getNumberOfPages()) : fixed.pageNumber();
        while (document.getNumberOfPages() < targetPageNumber) {
            document.addNewPage(pageSize);
        }
        renderFixedOnPage(element, document.getPage(targetPageNumber), fixed.x(), fixed.y(), fixed.width(), opacity);
    }

    private void renderFixedOnPage(LayoutElement element, PdfPage targetPage, float x, float y, float width,
                                   float opacity) {
        var previousPage = page;
        page = targetPage;
        try {
            switch (element) {
                case AreaBreak ignored -> newPage();
                case Paragraph paragraph -> {
                    var style = paragraph.style();
                    var context = resolveTextContext(style, defaultText);
                    var contentWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight());
                    var layout = layoutParagraph(paragraph, contentWidth, context);
                    var height = Math.max(floatOr(style.height(), 0), layout.height() + style.paddingTop() + style.paddingBottom());
                    drawBlockDecoration(style, x, y, width, height, opacity);
                    renderLines(layout, x + style.paddingLeft(), y + height - style.paddingTop(), contentWidth,
                        context.textAlignment(), opacity);
                    annotate(style, x, y, width, height);
                }
                case Div div -> {
                    var style = div.style();
                    var height = estimateDivBox(div, width, defaultText);
                    drawBlockDecoration(style, x, y, width, height, opacity);
                    var previousBreaks = allowPageBreaks;
                    var savedTop = cursorTop;
                    allowPageBreaks = false;
                    try {
                        cursorTop = y + height - style.paddingTop();
                        var context = resolveTextContext(style, defaultText);
                        var childX = x + style.paddingLeft();
                        var childWidth = Math.max(1f, width - style.paddingLeft() - style.paddingRight());
                        for (var child : div.children()) {
                            renderFlow(child, context, childX, childWidth);
                        }
                    } finally {
                        cursorTop = savedTop;
                        allowPageBreaks = previousBreaks;
                    }
                }
                case Image image -> PdfDrawing.image(document, targetPage, image.source(), x, y,
                    image.getImageScaledWidth(), image.getImageScaledHeight());
                case LineSeparator separator -> PdfDrawing.line(document, targetPage, separator.line().color(),
                    separator.line().lineWidth(), x, y, x + width, y);
                case ListBlock list -> {
                    var previousBreaks = allowPageBreaks;
                    var savedTop = cursorTop;
                    allowPageBreaks = false;
                    try {
                        cursorTop = y + estimate(list, width, defaultText);
                        renderFlowList(list, defaultText, x, width);
                    } finally {
                        cursorTop = savedTop;
                        allowPageBreaks = previousBreaks;
                    }
                }
                case Table table -> {
                    var previousBreaks = allowPageBreaks;
                    var savedTop = cursorTop;
                    allowPageBreaks = false;
                    try {
                        cursorTop = y + estimate(table, width, defaultText);
                        renderFlowTable(table, defaultText, x, width);
                    } finally {
                        cursorTop = savedTop;
                        allowPageBreaks = previousBreaks;
                    }
                }
                default -> throw new IllegalArgumentException("Unsupported fixed element: " + element.getClass().getName());
            }
        } finally {
            page = previousPage;
        }
    }

    private void drawBlockDecoration(Style style, float x, float y, float width, float height, float opacity) {
        drawBackground(style, x, y, width, height, opacity);
        PdfDrawing.borders(document, page, style.borderTop(), style.borderRight(), style.borderBottom(),
            style.borderLeft(), x, y, width, height, style.borderRadius());
    }

    private void drawBackground(Style style, float x, float y, float width, float height, float opacity) {
        if (style.backgroundGradient() != null) {
            PdfDrawing.fillGradient(document, page, style.backgroundGradient(), x, y, width, height,
                style.borderRadius(), opacity);
        } else if (style.backgroundColor() != null) {
            PdfDrawing.fillRounded(document, page, style.backgroundColor(), x, y, width, height,
                style.borderRadius(), opacity);
        }
    }

    private TextContext resolveTextContext(Style style, TextContext inherited) {
        var font = style.font() == null ? inherited.font() : style.font();
        if (SkaldSans.isFace(font)) {
            font = SkaldSans.create(style.bold() || font.bold(), style.italic() || font.italic());
        }
        return new TextContext(
            font,
            style.fontSize(inherited.fontSize()),
            style.fontColor(inherited.color()),
            style.textAlignment(inherited.textAlignment()),
            style.resolvedLeading(inherited.multipliedLeading()),
            style.underline() || inherited.underline(),
            style.strikethrough() || inherited.strikethrough(),
            style.resolvedOverflowWrap(inherited.overflowWrap()),
            inherited.fallbacks()
        );
    }

    private PdfFont resolveFont(int codePoint, TextContext context) {
        if (context.font().supports(codePoint) || Character.isWhitespace(codePoint)) {
            return context.font();
        }
        for (var fallback : context.fallbacks()) {
            if (fallback.supports(codePoint)) {
                return fallback;
            }
        }
        return context.font();
    }

    private void annotate(Style style, float x, float y, float width, float height) {
        annotate(style, x, y, width, height, true);
    }

    private void annotate(Style style, float x, float y, float width, float height, boolean registerLocalDestination) {
        PdfDrawing.link(page, x, y, width, height, style.destinationUri(), style.destinationPage(),
            style.namedDestination());
        if (registerLocalDestination && style.localDestination() != null) {
            document.addNamedDestination(style.localDestination(), currentPageNumber(), y + height);
        }
    }

    private int currentPageNumber() {
        var count = document.getNumberOfPages();
        if (count == 0) {
            return 1;
        }
        if (document.getPage(count) == page) {
            return count;
        }
        for (int pageNumber = 1; pageNumber < count; pageNumber++) {
            if (document.getPage(pageNumber) == page) {
                return pageNumber;
            }
        }
        return count;
    }

    private static List<Row> rows(List<Cell> cells, int numberOfColumns) {
        var rows = new ArrayList<Row>();
        var occupancy = new int[numberOfColumns];
        var iterator = cells.iterator();
        Cell pending = iterator.hasNext() ? iterator.next() : null;
        while (pending != null || remainingOccupancy(occupancy)) {
            var current = new ArrayList<PlacedCell>();
            var column = 0;
            while (column < numberOfColumns) {
                if (occupancy[column] > 0) {
                    column++;
                    continue;
                }
                if (pending == null) {
                    break;
                }
                if (column + pending.columnSpan() > numberOfColumns) {
                    throw new IllegalArgumentException("Cell span exceeds the table width");
                }
                for (int occupied = column; occupied < column + pending.columnSpan(); occupied++) {
                    if (occupancy[occupied] > 0) {
                        throw new IllegalArgumentException("Cell overlaps a row-spanned column");
                    }
                    occupancy[occupied] = pending.rowSpan();
                }
                current.add(new PlacedCell(pending, column));
                column += pending.columnSpan();
                pending = iterator.hasNext() ? iterator.next() : null;
            }
            if (current.isEmpty() && !remainingOccupancy(occupancy)) {
                break;
            }
            rows.add(new Row(List.copyOf(current)));
            for (int index = 0; index < occupancy.length; index++) {
                if (occupancy[index] > 0) {
                    occupancy[index]--;
                }
            }
        }
        if (pending != null) {
            throw new IllegalArgumentException("Table has leftover cells that do not fit the grid");
        }
        return List.copyOf(rows);
    }

    private static boolean remainingOccupancy(int[] occupancy) {
        for (var value : occupancy) {
            if (value > 0) {
                return true;
            }
        }
        return false;
    }

    private float[] resolvedColumnWidths(Table table, float tableWidth, TextContext inherited,
                                         List<Row> headerRows, List<Row> bodyRows, List<Row> footerRows) {
        var preferred = preferredColumnWidths(table, tableWidth);
        var mins = columnMinContentWidths(table.numberOfColumns(), headerRows, bodyRows, footerRows, inherited);
        return honorMinContent(preferred, mins, tableWidth);
    }

    private static float[] preferredColumnWidths(Table table, float tableWidth) {
        var units = table.columnUnits();
        if (units == null) {
            return resolvedColumnWidths(table.columnWidths(), tableWidth);
        }
        var pointTotal = 0f;
        var percentTotal = 0f;
        for (var unit : units) {
            if (unit.unitType() == UnitValue.UnitType.POINT) {
                pointTotal += unit.value();
            } else {
                percentTotal += unit.value();
            }
        }
        var percentBudget = percentTotal <= 0 ? 0f : tableWidth * percentTotal / 100f;
        if (pointTotal + percentBudget > tableWidth && percentTotal > 0) {
            percentBudget = Math.max(0f, tableWidth - pointTotal);
        }
        var result = new float[units.length];
        for (int index = 0; index < units.length; index++) {
            var unit = units[index];
            result[index] = unit.unitType() == UnitValue.UnitType.POINT
                ? unit.value()
                : percentTotal == 0 ? 0f : percentBudget * unit.value() / percentTotal;
        }
        return result;
    }

    private float[] columnMinContentWidths(int numberOfColumns, List<Row> headerRows, List<Row> bodyRows,
                                           List<Row> footerRows, TextContext inherited) {
        var mins = new float[numberOfColumns];
        addColumnMins(mins, headerRows, inherited);
        addColumnMins(mins, bodyRows, inherited);
        addColumnMins(mins, footerRows, inherited);
        return mins;
    }

    private void addColumnMins(float[] mins, List<Row> rows, TextContext inherited) {
        for (var row : rows) {
            for (var placed : row.cells()) {
                if (placed.cell().columnSpan() != 1) {
                    continue;
                }
                mins[placed.column()] = Math.max(mins[placed.column()],
                    minCellContentWidth(placed.cell(), inherited));
            }
        }
    }

    private float minCellContentWidth(Cell cell, TextContext inherited) {
        var style = cell.style();
        var context = resolveTextContext(style, inherited);
        var content = 0f;
        for (var child : cell.children()) {
            if (child instanceof Paragraph paragraph) {
                var paragraphContext = resolveTextContext(paragraph.style(), context);
                var anywhere = paragraphContext.overflowWrap() == OverflowWrap.ANYWHERE;
                for (var token : tokens(paragraph, paragraphContext)) {
                    if ("\n".equals(token.value()) || token.value().isBlank()) {
                        continue;
                    }
                    if (anywhere) {
                        content = Math.max(content, maxCodePointWidth(token));
                    } else {
                        content = Math.max(content, token.width());
                    }
                }
            }
        }
        return style.paddingLeft() + content + style.paddingRight() + horizontalBorderSpace(style);
    }

    private static float maxCodePointWidth(ResolvedText token) {
        var value = token.value();
        var max = 0f;
        for (int offset = 0; offset < value.length();) {
            var codePoint = value.codePointAt(offset);
            var charCount = Character.charCount(codePoint);
            max = Math.max(max, token.font().getWidth(codePoint, token.fontSize()));
            offset += charCount;
        }
        return max;
    }

    private static float[] honorMinContent(float[] preferred, float[] mins, float tableWidth) {
        var result = preferred.clone();
        var minTotal = 0f;
        for (int index = 0; index < result.length; index++) {
            mins[index] = Math.max(mins[index], 1f);
            result[index] = Math.max(result[index], mins[index]);
            minTotal += mins[index];
        }
        var total = sum(result);
        if (total <= tableWidth) {
            return result;
        }
        if (minTotal >= tableWidth) {
            for (int index = 0; index < result.length; index++) {
                result[index] = mins[index] * tableWidth / minTotal;
            }
            return result;
        }
        var surplus = 0f;
        for (int index = 0; index < result.length; index++) {
            surplus += Math.max(0f, result[index] - mins[index]);
        }
        var overflow = total - tableWidth;
        for (int index = 0; index < result.length; index++) {
            var extra = Math.max(0f, result[index] - mins[index]);
            result[index] -= surplus == 0f ? 0f : overflow * extra / surplus;
        }
        return result;
    }

    private static float[] resolvedColumnWidths(float[] weights, float tableWidth) {
        var total = 0f;
        for (float weight : weights) {
            total += weight;
        }
        var result = new float[weights.length];
        for (int index = 0; index < weights.length; index++) {
            result[index] = tableWidth * weights[index] / total;
        }
        return result;
    }

    private static float sum(float[] values, int from, int to) {
        var result = 0f;
        for (int index = from; index < Math.min(to, values.length); index++) {
            result += values[index];
        }
        return result;
    }

    private static float alignedX(float left, float available, float width, HorizontalAlignment alignment) {
        return switch (alignment) {
            case LEFT -> left;
            case CENTER -> left + (available - width) / 2f;
            case RIGHT -> left + available - width;
        };
    }

    private static float resolveWidth(UnitValue unitValue, float available, float fallback) {
        if (unitValue == null) {
            return fallback;
        }
        return switch (unitValue.unitType()) {
            case POINT -> unitValue.value();
            case PERCENT -> available * unitValue.value() / 100f;
            case POINT_ARRAY, PERCENT_ARRAY -> fallback;
        };
    }

    private static float floatOr(float value, float fallback) {
        return Float.isNaN(value) ? fallback : value;
    }

    private void ensurePage() {
        if (page == null) {
            page = document.addNewPage(pageSize);
            cursorTop = pageSize.getHeight() - topInset();
        }
    }

    private void newPage() {
        if (!allowPageBreaks) {
            return;
        }
        page = document.addNewPage(pageSize);
        cursorTop = pageSize.getHeight() - topInset();
    }

    private float renderNested(LayoutElement element, TextContext inherited, float x, float top, float width) {
        var previousBreaks = allowPageBreaks;
        var savedTop = cursorTop;
        allowPageBreaks = false;
        cursorTop = top;
        try {
            renderFlow(element, inherited, x, width);
            return cursorTop;
        } finally {
            cursorTop = savedTop;
            allowPageBreaks = previousBreaks;
        }
    }

    private static float[] fittedImageSize(Image image, float availableWidth) {
        var width = Math.min(image.getImageScaledWidth(), Math.max(1f, availableWidth));
        var scale = width / Math.max(image.getImageScaledWidth(), 0.01f);
        return new float[] {width, image.getImageScaledHeight() * scale};
    }

    private float contentWidth() {
        return pageSize.getWidth() - leftMargin - rightMargin;
    }

    private float contentHeight() {
        return pageSize.getHeight() - topInset() - bottomInset();
    }

    private float remainingHeight() {
        return cursorTop - bottomInset();
    }

    private float topInset() {
        return topMargin + headerBand(document.getNumberOfPages());
    }

    private float headerBand(int pageNumber) {
        return pageNumber <= 1 && firstHeaderHeight > 0 ? firstHeaderHeight : headerHeight;
    }

    private float bottomInset() {
        return bottomMargin + footerHeight;
    }

    private record TextContext(PdfFont font, float fontSize, Color color, TextAlignment textAlignment,
                               float multipliedLeading, boolean underline, boolean strikethrough,
                               OverflowWrap overflowWrap, List<PdfFont> fallbacks) {
    }

    private record SplitCellLine(TextLine line, boolean lastLineOfParagraph, float leftInset, float paragraphWidth,
                                 TextAlignment alignment, float gapBefore) {
    }

    private static final class SplitCell {
        private final Cell cell;
        private final float x;
        private final float width;
        private final float continuationTopPadding;
        private final float trailingSpace;
        private final List<SplitCellLine> lines;
        private int nextLine;

        private SplitCell(Cell cell, float x, float width, float continuationTopPadding,
                          float trailingSpace, List<SplitCellLine> lines) {
            this.cell = cell;
            this.x = x;
            this.width = width;
            this.continuationTopPadding = continuationTopPadding;
            this.trailingSpace = trailingSpace;
            this.lines = lines;
        }
    }

    private record ResolvedText(String value, PdfFont font, float fontSize, Color color, float width,
                                boolean underline, boolean strikethrough) {
    }

    private static final class ParagraphCache {
        @Nullable TextContext tokensContext;
        @Nullable List<ResolvedText> tokens;
        @Nullable TextContext layoutContext;
        int layoutWidthBits;
        @Nullable ParagraphLayout layout;
    }

    private record TextFragment(String value, PdfFont font, float fontSize, Color color, float width,
                                boolean underline, boolean strikethrough) {
    }

    private record TextLine(List<TextFragment> fragments, float width, float height, boolean hardBreak) {
        int wordGaps() {
            var gaps = 0;
            for (var fragment : fragments) {
                if (fragment.value().isBlank()) {
                    gaps++;
                }
            }
            return gaps;
        }
    }

    private record ParagraphLayout(List<TextLine> lines, float height) {
    }

    private record PlacedCell(Cell cell, int column) {
    }

    private record Row(List<PlacedCell> cells) {
    }

    private static final class LineBuilder {
        private final List<TextFragment> fragments = new ArrayList<>();
        private float width;
        private float maximumFontSize;

        void add(ResolvedText text, float textWidth) {
            fragments.add(new TextFragment(text.value(), text.font(), text.fontSize(), text.color(), textWidth,
                text.underline(), text.strikethrough()));
            width += textWidth;
            maximumFontSize = Math.max(maximumFontSize, text.fontSize());
        }

        void trimTrailingWhitespace() {
            var recomputeFontSize = false;
            while (!fragments.isEmpty() && fragments.getLast().value().isBlank()) {
                var removed = fragments.removeLast();
                width -= removed.width();
                if (removed.fontSize() >= maximumFontSize) {
                    recomputeFontSize = true;
                }
            }
            if (fragments.isEmpty()) {
                width = 0f;
                maximumFontSize = 0f;
            } else if (recomputeFontSize) {
                maximumFontSize = 0f;
                for (var fragment : fragments) {
                    maximumFontSize = Math.max(maximumFontSize, fragment.fontSize());
                }
            }
        }

        boolean empty() {
            return fragments.isEmpty();
        }

        float width() {
            return width;
        }

        TextLine finish(TextContext context, boolean hardBreak) {
            var height = Math.max(MINIMUM_LINE_HEIGHT,
                (maximumFontSize == 0 ? context.fontSize() : maximumFontSize) * context.multipliedLeading());
            return new TextLine(List.copyOf(fragments), width, height, hardBreak);
        }
    }
}
