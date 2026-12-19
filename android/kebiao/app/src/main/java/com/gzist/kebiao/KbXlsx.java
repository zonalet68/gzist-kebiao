package com.gzist.kebiao;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * 原生 xlsx 读写（不依赖第三方库）：
 * 读 = 解 zip 取 sharedStrings + sheet1，按单元格坐标还原成行数组；
 * 写 = 生成最小可用的 xlsx（inlineStr + 数字单元格）。
 */
final class KbXlsx {

    // ==================== 读 ====================

    static List<KbEngine.Course> read(InputStream in) throws Exception {
        Map<String, byte[]> parts = new HashMap<>();
        ZipInputStream zis = new ZipInputStream(in);
        ZipEntry e;
        while ((e = zis.getNextEntry()) != null) {
            String n = e.getName();
            if (n.equals("xl/sharedStrings.xml") || n.startsWith("xl/worksheets/")) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int k;
                while ((k = zis.read(buf)) > 0) bo.write(buf, 0, k);
                parts.put(n, bo.toByteArray());
            }
        }
        zis.close();
        if (parts.isEmpty()) throw new Exception("不是有效的 xlsx 文件");

        List<String> shared = new ArrayList<>();
        byte[] ss = parts.get("xl/sharedStrings.xml");
        if (ss != null) {
            NodeList sis = doc(ss).getElementsByTagName("si");
            for (int i = 0; i < sis.getLength(); i++) shared.add(textOf((Element) sis.item(i)));
        }

        List<String> keys = new ArrayList<>(parts.keySet());
        Collections.sort(keys);
        String sheetKey = null;
        for (String k : keys) if (k.endsWith("/sheet1.xml")) { sheetKey = k; break; }
        if (sheetKey == null) {
            for (String k : keys) if (k.startsWith("xl/worksheets/")) { sheetKey = k; break; }
        }
        if (sheetKey == null) return new ArrayList<>();
        return KbCsv.parseRows(sheetRows(doc(parts.get(sheetKey)), shared));
    }

    private static Document doc(byte[] data) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(data));
    }

    /** si / is 里所有 t 节点文字拼接，兼容富文本多段 */
    private static String textOf(Element el) {
        NodeList ts = el.getElementsByTagName("t");
        if (ts.getLength() == 0) return el.getTextContent();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ts.getLength(); i++) sb.append(ts.item(i).getTextContent());
        return sb.toString();
    }

    private static List<List<String>> sheetRows(Document d, List<String> shared) {
        List<List<String>> rows = new ArrayList<>();
        NodeList rl = d.getElementsByTagName("row");
        for (int i = 0; i < rl.getLength(); i++) {
            Element row = (Element) rl.item(i);
            TreeMap<Integer, String> cells = new TreeMap<>();
            NodeList cl = row.getElementsByTagName("c");
            int autoCol = 0;
            for (int j = 0; j < cl.getLength(); j++) {
                Element c = (Element) cl.item(j);
                String ref = c.getAttribute("r");
                int col = ref == null || ref.isEmpty() ? autoCol : colOf(ref);
                autoCol = col + 1;
                String t = c.getAttribute("t");
                String v;
                if ("s".equals(t)) {
                    String raw = valueOf(c);
                    try {
                        v = shared.get(Integer.parseInt(raw.trim()));
                    } catch (Exception ex) {
                        v = "";
                    }
                } else if ("inlineStr".equals(t)) {
                    NodeList is = c.getElementsByTagName("t");
                    v = is.getLength() > 0 ? is.item(0).getTextContent() : "";
                } else {
                    v = valueOf(c);
                }
                if (v != null && !v.isEmpty()) cells.put(col, v);
            }
            List<String> list = new ArrayList<>();
            for (Map.Entry<Integer, String> en : cells.entrySet()) {
                while (list.size() < en.getKey()) list.add("");
                list.add(en.getValue());
            }
            rows.add(list);
        }
        return rows;
    }

    private static String valueOf(Element c) {
        NodeList vs = c.getElementsByTagName("v");
        return vs.getLength() > 0 ? vs.item(0).getTextContent() : "";
    }

    /** "C5" → 2（0 起） */
    private static int colOf(String ref) {
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') col = col * 26 + (ch - 'A' + 1);
            else if (ch >= 'a' && ch <= 'z') col = col * 26 + (ch - 'a' + 1);
            else break;
        }
        return Math.max(0, col - 1);
    }

    // ==================== 写 ====================

    static byte[] write(List<KbEngine.Course> courses) throws Exception {
        List<List<String>> rows = KbCsv.exportRows(courses);
        StringBuilder sd = new StringBuilder();
        for (int r = 0; r < rows.size(); r++) {
            sd.append("<row r=\"").append(r + 1).append("\">");
            List<String> row = rows.get(r);
            for (int c = 0; c < row.size(); c++) {
                String ref = colName(c) + (r + 1);
                String v = row.get(c);
                if (v != null && v.matches("^-?\\d+(\\.\\d+)?$")) {
                    sd.append("<c r=\"").append(ref).append("\"><v>").append(v).append("</v></c>");
                } else {
                    sd.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                            .append(esc(v == null ? "" : v)).append("</t></is></c>");
                }
            }
            sd.append("</row>");
        }
        String sheet = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetData>" + sd + "</sheetData></worksheet>";

        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(bo);
        put(zos, "[Content_Types].xml", CONTENT_TYPES);
        put(zos, "_rels/.rels", ROOT_RELS);
        put(zos, "xl/workbook.xml", WORKBOOK);
        put(zos, "xl/_rels/workbook.xml.rels", WB_RELS);
        put(zos, "xl/worksheets/sheet1.xml", sheet);
        zos.close();
        return bo.toByteArray();
    }

    private static void put(ZipOutputStream zos, String name, String content) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes("UTF-8"));
        zos.closeEntry();
    }

    private static String colName(int idx) {
        StringBuilder sb = new StringBuilder();
        int n = idx + 1;
        while (n > 0) {
            int r = (n - 1) % 26;
            sb.insert(0, (char) ('A' + r));
            n = (n - 1) / 26;
        }
        return sb.toString();
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static final String CONTENT_TYPES =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                    + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
                    + "</Types>";

    private static final String ROOT_RELS =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                    + "</Relationships>";

    private static final String WORKBOOK =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                    + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                    + "<sheets><sheet name=\"课表\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>";

    private static final String WB_RELS =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
                    + "</Relationships>";
}
