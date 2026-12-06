package fr.tiogars.domaintemplate.api.artifacts;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

/** Renders generated documents (message export, presentation slides) as PDF with PDFBox. */
@Component
public class PdfArtifacts {
    private static final String FONT = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final float MARGIN = 50;

    /** One slide of a generated presentation. */
    public record Slide(String title, List<String> bullets) {
    }

    /** A4 portrait document: a title followed by wrapped paragraphs. */
    public byte[] document(String title, String text) throws IOException {
        try (PDDocument pdf = new PDDocument()) {
            Canvas canvas = new Canvas(pdf, PDRectangle.A4);
            canvas.page();
            canvas.write(title, 18, 0);
            canvas.gap(10);
            for (String paragraph : text.split("\\R", -1)) {
                canvas.write(paragraph, 11, 0);
            }
            return canvas.finish(title);
        }
    }

    /** Landscape presentation: a cover page then one page per slide. */
    public byte[] presentation(String title, List<Slide> slides) throws IOException {
        try (PDDocument pdf = new PDDocument()) {
            PDRectangle landscape = new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth());
            Canvas canvas = new Canvas(pdf, landscape);
            canvas.page();
            canvas.gap(landscape.getHeight() / 3);
            canvas.write(title, 30, 0);
            for (Slide slide : slides) {
                canvas.page();
                canvas.write(slide.title(), 24, 0);
                canvas.gap(14);
                for (String bullet : slide.bullets()) {
                    canvas.write("•  " + bullet, 16, 18);
                    canvas.gap(4);
                }
            }
            return canvas.finish(title);
        }
    }

    /** Sequential writer handling wrapping, pagination and glyphs missing from the embedded font. */
    private static final class Canvas {
        private final PDDocument pdf;
        private final PDRectangle size;
        private final PDType0Font font;
        private PDPageContentStream stream;
        private float cursor;

        Canvas(PDDocument pdf, PDRectangle size) throws IOException {
            this.pdf = pdf;
            this.size = size;
            try (InputStream input = PdfArtifacts.class.getResourceAsStream(FONT)) {
                if (input == null) {
                    throw new IOException("Embedded PDF font missing");
                }
                this.font = PDType0Font.load(pdf, input);
            }
        }

        void page() throws IOException {
            closeStream();
            PDPage page = new PDPage(size);
            pdf.addPage(page);
            stream = new PDPageContentStream(pdf, page);
            cursor = size.getHeight() - MARGIN;
        }

        void gap(float points) {
            cursor -= points;
        }

        void write(String text, float fontSize, float indent) throws IOException {
            float width = size.getWidth() - 2 * MARGIN - indent;
            for (String line : wrap(printable(text), fontSize, width)) {
                if (cursor - fontSize < MARGIN) {
                    page();
                }
                cursor -= fontSize * 1.35f;
                stream.beginText();
                stream.setFont(font, fontSize);
                stream.newLineAtOffset(MARGIN + indent, cursor);
                stream.showText(line);
                stream.endText();
            }
        }

        byte[] finish(String title) throws IOException {
            closeStream();
            pdf.getDocumentInformation().setTitle(printable(title));
            pdf.getDocumentInformation().setProducer("Assistant");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            pdf.save(output);
            return output.toByteArray();
        }

        private List<String> wrap(String text, float fontSize, float width) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder line = new StringBuilder();
            for (String word : text.split(" ", -1)) {
                String candidate = line.isEmpty() ? word : line + " " + word;
                if (line.isEmpty() || measure(candidate, fontSize) <= width) {
                    line.setLength(0);
                    line.append(candidate);
                } else {
                    lines.add(line.toString());
                    line.setLength(0);
                    line.append(word);
                }
                while (measure(line.toString(), fontSize) > width && line.length() > 1) {
                    int cut = line.length() - 1;
                    while (cut > 1 && measure(line.substring(0, cut), fontSize) > width) {
                        cut--;
                    }
                    lines.add(line.substring(0, cut));
                    line.delete(0, cut);
                }
            }
            lines.add(line.toString());
            return lines;
        }

        private float measure(String text, float fontSize) throws IOException {
            return font.getStringWidth(text) / 1000 * fontSize;
        }

        /** Replaces control characters and glyphs the embedded font cannot encode. */
        private String printable(String text) throws IOException {
            StringBuilder result = new StringBuilder();
            for (int codePoint : text.codePoints().toArray()) {
                String character = Character.isISOControl(codePoint) ? " " : Character.toString(codePoint);
                try {
                    font.encode(character);
                    result.append(character);
                } catch (IllegalArgumentException exception) {
                    result.append('?');
                }
            }
            return result.toString();
        }

        private void closeStream() throws IOException {
            if (stream != null) {
                stream.close();
                stream = null;
            }
        }
    }
}
