package com.szb.agent.admin.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Component
public class TaxCalculatorTool implements BaseTool {

    private final String START_POINT = "5000";

    @Tool(name = "tax_calculateTax", description = "输入税前月薪、社保公积金个人扣除额、专项附加扣除额，计算月应纳税额、个税金额及税后实发到手工资")
    public String calculateTax(double grossSalary, double socialDeduction, double specialDeduction) {
        if (grossSalary <= 0) {
            return "税前工资必须大于 0 元。";
        }
            BigDecimal bdGross = BigDecimal.valueOf(grossSalary);
            BigDecimal bdThreshold = BigDecimal.valueOf(5000); // 起征点
            BigDecimal bdSocial = BigDecimal.valueOf(Math.max(0, socialDeduction));
            BigDecimal bdSpecial = BigDecimal.valueOf(Math.max(0, specialDeduction));

            // 应纳税所得额 = 税前工资 - 5000 - 社保个人扣除 - 专项附加扣除
            BigDecimal taxableIncome = bdGross.subtract(bdThreshold).subtract(bdSocial).subtract(bdSpecial);
            if (taxableIncome.compareTo(BigDecimal.ZERO) <= 0) {
                return String.format("【个税计算结果明细】\n" +
                                "- 税前月薪: %,.2f 元\n" +
                                "- 专项扣除项 (社保等): %,.2f 元\n" +
                                "- 专项附加扣除额: %,.2f 元\n" +
                                "- 应纳税所得额: 0.00 元 (未达到纳税标准)\n" +
                                "- 本月应纳个税: 0.00 元\n" +
                                "- 实发到手工资: %,.2f 元",
                        grossSalary, bdSocial.doubleValue(), bdSpecial.doubleValue(), bdGross.subtract(bdSocial).doubleValue());
            }
        double rate;
        double quickDeduction;

        // 根据月度级联税率阶梯匹配（简化按月换算）
        double incomeVal = taxableIncome.doubleValue();
        if (incomeVal <= 3000) {
            rate = 0.03;
            quickDeduction = 0;
        } else if (incomeVal <= 12000) {
            rate = 0.10;
            quickDeduction = 210;
        } else if (incomeVal <= 25000) {
            rate = 0.20;
            quickDeduction = 1410;
        } else if (incomeVal <= 35000) {
            rate = 0.25;
            quickDeduction = 2660;
        } else if (incomeVal <= 55000) {
            rate = 0.30;
            quickDeduction = 4410;
        } else if (incomeVal <= 80000) {
            rate = 0.35;
            quickDeduction = 7160;
        } else {
            rate = 0.45;
            quickDeduction = 15160;
        }
        BigDecimal tax = taxableIncome.multiply(BigDecimal.valueOf(rate))
                .subtract(BigDecimal.valueOf(quickDeduction))
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal netSalary = bdGross.subtract(bdSocial).subtract(tax).setScale(2, RoundingMode.HALF_UP);

        return String.format("【个税计算结果明细】\n" +
                        "- 税前月薪: %,.2f 元\n" +
                        "- 专项扣除项 (社保等): %,.2f 元\n" +
                        "- 专项附加扣除额: %,.2f 元\n" +
                        "- 应纳税所得额: %,.2f 元\n" +
                        "- 适用税率: %d%% (速算扣除数: %,.2f 元)\n" +
                        "- 本月应交个税: %,.2f 元\n" +
                        "- 税后实发到手工资: %,.2f 元",
                grossSalary, bdSocial.doubleValue(), bdSpecial.doubleValue(), taxableIncome.doubleValue(),
                (int)(rate * 100), quickDeduction, tax.doubleValue(), netSalary.doubleValue());
    }
}
