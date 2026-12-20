package com.pandora.server.crm;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContractReaderTest {
    @Test
    void extractsEmployeeOnlyAndNeverGrantsAuthority() {
        var values = ContractReader.extract("""
                劳动合同
                甲方：潘多拉 联系电话：10000000001
                乙方（劳动者）：测试人员 性别：女
                联系电话：10000000002
                身份证号码：000000199001010001
                入职日期：2026年3月2日
                合同期限：自2026年3月2日起至2027年3月1日
                组织身份：管理员
                """);
        assertEquals("测试人员",values.get("name"));
        assertEquals("女",values.get("gender"));
        assertEquals("10000000002",values.get("phone"));
        assertEquals("2026-03-02",values.get("hiredOn"));
        assertEquals("2026-03-02",values.get("startsOn"));
        assertEquals("2027-03-01",values.get("endsOn"));
        assertFalse(values.containsKey("role"));
    }

    @Test
    void scanWithSplitLabelsAndDashes() {
        var values = ContractReader.extract("乙 方 ： 周 四\n性 别 ： 男\n入 职 日 期 ：\n2025 一 12 一 01");
        assertEquals("周四",values.get("name"));
        assertEquals("2025-12-01",values.get("hiredOn"));
    }

    @Test
    void missingFieldsRemainEmpty() {
        assertTrue(ContractReader.extract("入职日期：2026年2月30日").isEmpty());
    }
}
