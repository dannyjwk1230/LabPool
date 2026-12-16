package edu.labpool;

import java.math.BigDecimal;
import org.springframework.stereotype.Component;

@Component
public class ResourceUnits {
    private static final BigDecimal MIB_PER_GIB = BigDecimal.valueOf(1024);

    static BigDecimal toGib(Number memoryMib) {
        return BigDecimal.valueOf(memoryMib.longValue()).divide(MIB_PER_GIB);
    }

    static int fromForm(Integer memoryMib, BigDecimal memoryGib) {
        if (memoryGib == null && memoryMib != null) return memoryMib;
        if (memoryGib == null || memoryGib.signum() <= 0) {
            throw new LabService.Rejected("메모리 용량을 GiB 단위의 양수로 입력하세요.");
        }
        try {
            return memoryGib.multiply(MIB_PER_GIB).intValueExact();
        } catch (ArithmeticException invalid) {
            throw new LabService.Rejected("선택한 자원 풀의 메모리 입력 단위와 한도를 확인하세요.");
        }
    }

    public String gib(Number memoryMib) {
        var value = toGib(memoryMib).stripTrailingZeros();
        return value.setScale(Math.max(1, value.scale())).toPlainString();
    }

    public String percent(Number used, Number capacity) {
        return Math.round(100.0 * used.longValue() / capacity.longValue()) + "%";
    }
}
