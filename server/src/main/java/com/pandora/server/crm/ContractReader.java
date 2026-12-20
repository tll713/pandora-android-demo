package com.pandora.server.crm;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.imageio.ImageIO;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Only returns editable suggestions. Never accepts authority or access rights from document text. */
final class ContractReader {
    private static final String DATE = "(\\d{4})[-年./](\\d{1,2})[-月./](\\d{1,2})日?";
    private static final String LABEL = "[：:]?";
    private static final String NEXT = "(?=性别|身份证|公民身份|联系电话|手机|部门|岗位|出生|住址|民族|年龄|工作地点|职务|合同期限|[，,。;；\\n]|$)";
    private static final java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(2);

    static Map<String,String> preview(byte[] data) {
        if (!slots.tryAcquire()) throw CrmAccessService.invalid("正在识别其他合同，请稍后重试");
        try (PDDocument doc = Loader.loadPDF(data)) {
            if (doc.isEncrypted() || doc.getNumberOfPages() == 0) throw new IOException();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            PDFRenderer renderer = new PDFRenderer(doc);
            renderer.setSubsamplingAllowed(true);
            StringBuilder text = new StringBuilder();

            for (int i = 0; i < Math.min(8, doc.getNumberOfPages()); i++) {
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                String page = stripper.getText(doc);
                if (page.strip().length() < 45 && i < 3) {
                    var box = doc.getPage(i).getCropBox();
                    float max = Math.max(box.getWidth(), box.getHeight());
                    if (max > 0 && max < 5000) {
                        var png = new ByteArrayOutputStream();
                        ImageIO.write(renderer.renderImage(i, Math.min(2.5f, 2200 / max)), "png", png);
                        page += "\n" + ocr(png.toByteArray());
                    }
                }
                text.append(page).append('\n');
                if (text.length() > 80000) break;
            }
            return extract(text.toString());
        } catch (IOException | RuntimeException e) {
            throw CrmAccessService.invalid("无法读取合同，请使用未加密、可正常打开的 PDF");
        } finally {
            slots.release();
        }
    }

    private static String ocr(byte[] png) {
        Process process = null;
        try {
            ProcessBuilder cmd;
            if (System.getProperty("os.name").startsWith("Windows")) {
                try (var in = ContractReader.class.getResourceAsStream("/contract-ocr.ps1")) {
                    if (in == null) return "";
                    String script = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    cmd = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand",
                            Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE)));
                }
            } else {
                cmd = new ProcessBuilder("tesseract", "stdin", "stdout", "-l", "chi_sim+eng");
            }
            process = cmd.redirectError(ProcessBuilder.Redirect.DISCARD).start();
            var child = process;
            var output = new ByteArrayOutputStream();
            Thread io = Thread.startVirtualThread(() -> {
                try (var out = child.getOutputStream()) { out.write(png); }
                catch (IOException ignored) { return; }
                try (var in = child.getInputStream()) { output.write(in.readNBytes(64000)); }
                catch (IOException ignored) { }
            });
            if (process.waitFor(12, TimeUnit.SECONDS) && process.exitValue() == 0) {
                io.join(1000);
                return output.toString(StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
            // OCR is optional on servers without a local language pack.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null) process.destroyForcibly();
        }
        return "";
    }

    static Map<String,String> extract(String raw) {
        String text = raw.replaceAll("[\\p{Z}\\t\\r_]", "")
                .replaceAll("(?<=\\d)[一－—](?=\\d)", "-")
                .replaceAll("([：:])\\n+(?=[\\d\\p{IsHan}])", "$1")
                .replaceAll("(身份证号)[·．\\n]+(?=\\d)", "$1：");
        Map<String,String> result = new LinkedHashMap<>();
        var party = Pattern.compile("(?:员工姓名|劳动者姓名|乙方)(?:[（(](?:劳动者|员工|受聘人|签约人|姓名)[）)])?[：:]?").matcher(text);
        String employee = party.find() ? text.substring(party.start()) : text;
        capture(result, "name", employee, "(?:乙方(?:[（(](?:劳动者|员工|姓名|签约人)[）)])?|(?:员工|劳动者)?姓名)"+LABEL+"(?:姓名[：:])?([\\p{IsHan}·]{2,20}?)"+NEXT);
        capture(result, "gender", employee, "性别"+LABEL+"([男女])");
        capture(result, "phone", employee, "(?:手机(?:号码|号)?|联系电话|联系方式)"+LABEL+"(?:\\+86)?(1\\d{10})(?!\\d)");
        capture(result, "idNumber", employee, "(?:公民身份号码|身份证(?:件)?(?:号码|号)?)"+LABEL+"(\\d{17}[\\dXx])(?!\\d)");
        capture(result, "department", text, "(?:所属|工作|入职)?部门"+LABEL+"([^\\n，；]{1,40}?)"+NEXT);
        capture(result, "positionName", text, "(?:岗位名称|工作岗位|职位|职务|岗位)[：:]([^\\n，；]{1,60}?)"+NEXT);
        capture(result, "duties", text, "(?:岗位职责|工作职责)[：:]([^。\\n]{2,500}。?)");
        capture(result, "contractTitle", text, "(?:合同名称|协议名称)[：:]([^\\n]{2,150})");
        for (String[] t : new String[][]{{"合伙协议","PARTNER"},{"股东协议","SHAREHOLDER"},{"实习协议","INTERNSHIP"},
                {"劳务协议","SERVICE"},{"劳务合同","SERVICE"},{"劳动合同","LABOR"}}) {
            if (text.contains(t[0])) {
                result.put("contractType", t[1]);
                result.putIfAbsent("contractTitle", t[0]);
                break;
            }
        }
        date(result, "hiredOn", text, "入职(?:日期|时间|日)");
        date(result, "startsOn", text, "(?:(?:合同|协议)?(?:开始日期|起始日期|生效日期)|(?:合同|协议)期限[：:]?自?|自)");
        date(result, "endsOn", text, "(?:结束日期|终止日期|到期日|至|起至)");
        if (!result.containsKey("endsOn") && text.matches("(?s).*(?:合同期限|期限类型|协议期限)[：:]?(?:无固定期限|长期有效).*"))
            result.put("indefinite","true");
        return result;
    }

    private static void date(Map<String,String> out, String key, String text, String label) {
        var match = Pattern.compile(label + LABEL + DATE).matcher(text);
        if (match.find()) {
            try {
                out.put(key, LocalDate.of(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)),
                        Integer.parseInt(match.group(3))).toString());
            } catch (java.time.DateTimeException ignored) { }
        }
    }

    private static void capture(Map<String,String> out, String key, String text, String regex) {
        var matcher = Pattern.compile(regex).matcher(text);
        if (matcher.find()) out.put(key, matcher.group(1));
    }
}
