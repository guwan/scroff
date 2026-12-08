package com.scroff.server.service;

import com.scroff.server.entity.Device;
import com.scroff.server.repository.DeviceRepository;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 设备批量导入的核心逻辑测试：模板生成、逐行校验、文件内/DB 查重。
 */
class DeviceImportServiceTest {

    private final DeviceRepository repo = Mockito.mock(DeviceRepository.class);
    private final DeviceImportService service = new DeviceImportService(repo);

    @Test
    void templateIsNonEmptyXlsx() {
        byte[] data = service.buildTemplate();
        assertTrue(data.length > 1000);
        // xlsx 是 zip 容器，文件头为 PK
        assertEquals('P', data[0]);
        assertEquals('K', data[1]);
    }

    @Test
    void importValidRowAndSkipInvalid() {
        // DB 无冲突
        when(repo.findByHostAndAdbPort(anyString(), Mockito.anyInt())).thenReturn(Optional.empty());

        byte[] xlsx = workbookBytes(b -> {
            // 第 1 行（表头下方第一行数据）：合法
            b.row("设备A", "10.0.0.1", "5556", "叫号机", "一楼", "3", "");
            // 第 2 行：缺名称 → 错误
            b.row("", "10.0.0.2", "", "", "", "", "");
            // 第 3 行：端口非法 → 错误
            b.row("设备C", "10.0.0.3", "abc", "", "", "", "");
            // 第 4 行：与第 1 行 host:port 文件内重复 → 错误
            b.row("设备D", "10.0.0.1", "5556", "", "", "", "");
            // 第 5 行：端口留空 → 默认 5555，合法
            b.row("设备E", "10.0.0.5", "", "", "", "", "");
        });
        MockMultipartFile file = new MockMultipartFile(
                "file", "devices.xlsx", "application/octet-stream", xlsx);

        DeviceImportService.ImportResult r = service.importDevices(file);

        assertEquals(2, r.imported());
        assertEquals(1, r.duplicates().size(), "文件内重复应进 duplicates 列表");
        assertEquals(2, r.errors().size(), "缺名称/端口非法应进 errors 列表");
        assertTrue(r.duplicates().get(0).contains("重复"));
        // 保存的两台设备字段正确
        var captor = org.mockito.ArgumentCaptor.forClass(Device.class);
        Mockito.verify(repo, Mockito.times(2)).save(captor.capture());
        var saved = captor.getAllValues();
        assertEquals("设备A", saved.get(0).getName());
        assertEquals(5556, saved.get(0).getAdbPort());
        assertEquals("设备E", saved.get(1).getName());
        assertEquals(5555, saved.get(1).getAdbPort());
    }

    @Test
    void importSkipsDbDuplicate() {
        // 注意：Mockito 后定义的桩优先级更高，所以先写通用的"无冲突"，再写特定的"已有设备"
        when(repo.findByHostAndAdbPort(Mockito.anyString(), Mockito.anyInt())).thenReturn(Optional.empty());
        when(repo.findByHostAndAdbPort(eq("10.0.0.9"), eq(5555))).thenReturn(Optional.of(new Device()));

        byte[] xlsx = workbookBytes(b -> {
            b.row("已有设备", "10.0.0.9", "", "", "", "", "");
            b.row("新设备", "10.0.0.10", "", "", "", "", "");
        });
        MockMultipartFile file = new MockMultipartFile(
                "file", "devices.xlsx", "application/octet-stream", xlsx);

        DeviceImportService.ImportResult r = service.importDevices(file);

        assertEquals(1, r.imported());
        assertEquals(1, r.duplicates().size());
        assertEquals(0, r.errors().size());
        assertTrue(r.duplicates().get(0).contains("已存在"));
    }

    @Test
    void importRejectsNonExcelFile() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "fake.xlsx", "application/octet-stream", "这不是Excel".getBytes());
        DeviceImportService.ImportResult r = service.importDevices(file);
        assertEquals(0, r.imported());
        assertEquals(1, r.errors().size());
        assertTrue(r.errors().get(0).contains("Excel"), "actual=" + r.errors().get(0));
    }

    /** 构造器小助手：builder 里调 row(...) 逐行写数据，第 0 行是表头 */
    private byte[] workbookBytes(java.util.function.Consumer<SheetBuilder> fn) {
        try (Workbook wb = new XSSFWorkbook()) {
            var sheet = wb.createSheet("设备");
            var head = sheet.createRow(0);
            String[] headers = {"名称*", "ADB地址*", "端口", "分类", "位置", "排序", "备注"};
            for (int i = 0; i < headers.length; i++) {
                head.createCell(i).setCellValue(headers[i]);
            }
            var b = new SheetBuilder(sheet);
            fn.accept(b);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record SheetBuilder(org.apache.poi.ss.usermodel.Sheet sheet) {
        void row(String... values) {
            var row = sheet.createRow(sheet.getLastRowNum() + 1);
            for (int i = 0; i < values.length; i++) {
                row.createCell(i).setCellValue(values[i]);
            }
        }
    }
}
