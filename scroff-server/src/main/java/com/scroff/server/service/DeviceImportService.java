package com.scroff.server.service;

import com.scroff.server.entity.Device;
import com.scroff.server.repository.DeviceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 设备批量导入：Excel 模板生成 + 解析入库。
 *
 * <p>模板列（与 {@link #HEADERS} 一一对应）：
 * <pre>名称* | ADB地址(host)* | 端口 | 分类 | 位置 | 排序 | 备注</pre>
 *
 * <p>导入规则：
 * <ul>
 *   <li>名称 / ADB地址 为必填，为空的行记为错误并跳过</li>
 *   <li>端口留空默认 5555，非法值（非数字 / 超范围）记为错误</li>
 *   <li>排序留空默认 0</li>
 *   <li>host:port 与已有设备或文件内其他行重复 → 跳过并计数</li>
 *   <li>不校验 host 是否为合法 IP/域名（与手工新建保持一致，交给测试连接验证）</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeviceImportService {

    /** 模板表头。带 * 的为必填列。 */
    private static final String[] HEADERS = {"名称*", "ADB地址*", "端口", "分类", "位置", "排序", "备注"};

    private static final String SHEET_NAME = "设备";
    private static final int DEFAULT_PORT = 5555;
    /** 单次导入行数上限，防呆（Excel 粘贴大量空行 / 恶意文件） */
    private static final int MAX_ROWS = 1000;

    private final DeviceRepository deviceRepo;

    /**
     * 导入结果：入库数、重复跳过明细（host:port 已存在，含文件内重复）、格式错误明细（带 Excel 行号）。
     * 重复与错误分开返回，页面分别提示。
     */
    public record ImportResult(int imported, List<String> duplicates, List<String> errors) {
    }

    /**
     * 生成导入模板 xlsx：表头 + 2 行示例数据。
     * 示例行备注注明"导入前请删除"，但即使忘了删，这两行数据本身也是合法可导入的。
     */
    public byte[] buildTemplate() {
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet(SHEET_NAME);

            var headFont = wb.createFont();
            headFont.setBold(true);
            var headStyle = wb.createCellStyle();
            headStyle.setFont(headFont);

            Row head = sheet.createRow(0);
            for (int i = 0; i < HEADERS.length; i++) {
                var cell = head.createCell(i);
                cell.setCellValue(HEADERS[i]);
                cell.setCellStyle(headStyle);
            }

            writeRow(sheet, 1, "前台叫号机1", "192.168.1.101", "5555", "叫号机", "一楼大厅", "1", "示例行，导入前请删除");
            writeRow(sheet, 2, "二楼叫号机2", "192.168.1.102", "", "叫号机", "二楼窗口", "2", "示例行，导入前请删除（端口留空默认 5555）");

            // 列宽：按字符数粗略放大（POI 宽度单位 = 1/256 字符宽）
            int[] widths = {18, 18, 8, 12, 16, 8, 40};
            for (int i = 0; i < widths.length; i++) {
                sheet.setColumnWidth(i, widths[i] * 256);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("生成导入模板失败: " + e.getMessage(), e);
        }
    }

    private void writeRow(Sheet sheet, int rowIdx, String... values) {
        Row row = sheet.createRow(rowIdx);
        for (int i = 0; i < values.length; i++) {
            row.createCell(i).setCellValue(values[i]);
        }
    }

    /**
     * 解析上传的 Excel 并入库。
     * 校验全部逐行进行：合法行入库，非法行收集错误信息返回给页面展示。
     * 不做整体事务回滚（部分成功部分失败时，成功部分保留，失败原因逐行反馈）。
     */
    public ImportResult importDevices(MultipartFile file) {
        List<String> errors = new ArrayList<>();
        List<String> duplicates = new ArrayList<>();
        List<Device> toSave = new ArrayList<>();
        Set<String> fileSeen = new HashSet<>();   // 文件内 host:port 去重
        Set<String> dbSeen = new HashSet<>();     // 本次已查过 DB 的 host:port 缓存

        try (InputStream in = file.getInputStream();
             Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            if (sheet == null) {
                return new ImportResult(0, List.of(), List.of("Excel 中没有工作表"));
            }

            DataFormatter fmt = new DataFormatter();
            int last = Math.min(sheet.getLastRowNum(), MAX_ROWS);
            if (sheet.getLastRowNum() > MAX_ROWS) {
                errors.add("数据超过 " + MAX_ROWS + " 行，只处理前 " + MAX_ROWS + " 行");
            }

            for (int r = 1; r <= last; r++) {   // 第 0 行是表头
                Row row = sheet.getRow(r);
                if (isBlankRow(row, fmt)) continue;

                // Excel 行号 = r + 1（给用户看的行号含表头）
                String excelRow = "第" + (r + 1) + "行";
                String name = cell(row, 0, fmt);
                String host = cell(row, 1, fmt);
                String portText = cell(row, 2, fmt);
                String category = cell(row, 3, fmt);
                String location = cell(row, 4, fmt);
                String orderText = cell(row, 5, fmt);
                String notes = cell(row, 6, fmt);

                if (name.isEmpty()) {
                    errors.add(excelRow + "：名称为空");
                    continue;
                }
                if (host.isEmpty()) {
                    errors.add(excelRow + "：ADB地址为空");
                    continue;
                }
                if (name.length() > 100) {
                    errors.add(excelRow + "：名称超过 100 字符");
                    continue;
                }
                if (host.length() > 64) {
                    errors.add(excelRow + "：ADB地址超过 64 字符");
                    continue;
                }

                int port = DEFAULT_PORT;
                if (!portText.isEmpty()) {
                    try {
                        port = Integer.parseInt(portText);
                    } catch (NumberFormatException e) {
                        errors.add(excelRow + "：端口「" + portText + "」不是数字");
                        continue;
                    }
                    if (port < 1 || port > 65535) {
                        errors.add(excelRow + "：端口「" + portText + "」超出范围（1-65535）");
                        continue;
                    }
                }

                int sortOrder = 0;
                if (!orderText.isEmpty()) {
                    try {
                        sortOrder = Integer.parseInt(orderText);
                    } catch (NumberFormatException e) {
                        errors.add(excelRow + "：排序「" + orderText + "」不是数字");
                        continue;
                    }
                    if (sortOrder < 0) {
                        errors.add(excelRow + "：排序不能为负数");
                        continue;
                    }
                }

                String key = host + ":" + port;
                if (!fileSeen.add(key)) {
                    duplicates.add(excelRow + "：" + key + " 与文件内前面某行重复");
                    continue;
                }
                // DB 查重：fileSeen 已保证同一 key 只会走到这里一次，查过的直接判重
                if (dbSeen.contains(key)
                        || deviceRepo.findByHostAndAdbPort(host, port).isPresent()) {
                    dbSeen.add(key);
                    duplicates.add(excelRow + "：" + key + " 已存在");
                    continue;
                }
                dbSeen.add(key);

                Device d = new Device();
                d.setName(name);
                d.setHost(host);
                d.setAdbPort(port);
                d.setCategory(category.isEmpty() ? null : category);
                d.setLocation(location.isEmpty() ? null : location);
                d.setNotes(notes.isEmpty() ? null : notes);
                d.setSortOrder(sortOrder);
                d.setEnabled(Boolean.TRUE);
                toSave.add(d);
            }
        } catch (IOException e) {
            // POI 对"既不是 OLE2 也不是 OOXML"的输入抛 IOException，对损坏 zip 抛 RuntimeException，
            // 两种都归一成同一条用户可读的错误
            log.warn("设备导入：Excel 文件解析失败", e);
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("OLE2") || m.contains("OOXML") || m.contains("zip")
                    || m.contains("unsupported file type")) {
                return new ImportResult(0, List.of(), List.of("文件不是有效的 Excel 格式（支持 .xlsx / .xls）"));
            }
            return new ImportResult(0, List.of(), List.of("无法读取上传文件：" + m));
        } catch (RuntimeException e) {
            // POI 对非 Excel 文件抛 EmptyFileException / NotOfficeXmlFileException 等未检查异常
            log.warn("设备导入：Excel 文件格式异常", e);
            return new ImportResult(0, List.of(), List.of("文件不是有效的 Excel 格式（支持 .xlsx / .xls）"));
        }

        toSave.forEach(deviceRepo::save);
        log.info("设备导入完成：入库 {} 台，重复跳过 {} 行，格式错误 {} 行",
                toSave.size(), duplicates.size(), errors.size());
        return new ImportResult(toSave.size(), duplicates, errors);
    }

    /** 读取单元格并 trim；POI 的 DataFormatter 按显示格式取值，数字单元格（如端口 5555）不会变成 "5555.0" */
    private static String cell(Row row, int idx, DataFormatter fmt) {
        if (row == null) return "";
        String v = fmt.formatCellValue(row.getCell(idx));
        return v == null ? "" : v.trim();
    }

    private static boolean isBlankRow(Row row, DataFormatter fmt) {
        if (row == null) return true;
        for (int i = 0; i < HEADERS.length; i++) {
            if (!cell(row, i, fmt).isEmpty()) return false;
        }
        return true;
    }
}
