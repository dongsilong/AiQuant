package org.dromara.common.json.handler;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.annotation.JacksonStdImpl;
import tools.jackson.databind.ser.jdk.NumberSerializer;

import java.math.BigInteger;

/**
 * 超出 JS 最大最小值 处理
 *
 * @author Lion Li
 */
@JacksonStdImpl
public class BigNumberSerializer extends NumberSerializer {

    /**
     * 提供实例
     */
    public static final BigNumberSerializer INSTANCE = new BigNumberSerializer(Number.class);
    /**
     * 根据 JS Number.MAX_SAFE_INTEGER 与 Number.MIN_SAFE_INTEGER 得来
     */
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;
    /**
     * JavaScript 最小安全整数。
     */
    private static final long MIN_SAFE_INTEGER = -9007199254740991L;
    private static final BigInteger MAX_SAFE_BIG_INTEGER = BigInteger.valueOf(MAX_SAFE_INTEGER);
    private static final BigInteger MIN_SAFE_BIG_INTEGER = BigInteger.valueOf(MIN_SAFE_INTEGER);

    /**
     * 构造大数字序列化器。
     *
     * @param rawType 数字类型
     */
    public BigNumberSerializer(Class<? extends Number> rawType) {
        super(rawType);
    }

    /**
     * 序列化数字，超出 JS 安全整数范围时输出字符串。
     *
     * @param value    数字值
     * @param gen      JSON 生成器
     * @param provider 序列化上下文
     */
    @Override
    public void serialize(Number value, JsonGenerator gen, SerializationContext provider) {
        // BigInteger 不能先转 long 判断，否则超大整数可能回绕到安全范围。
        if (value instanceof BigInteger bigInteger) {
            if (bigInteger.compareTo(MIN_SAFE_BIG_INTEGER) >= 0 && bigInteger.compareTo(MAX_SAFE_BIG_INTEGER) <= 0) {
                super.serialize(value, gen, provider);
            } else {
                gen.writeString(value.toString());
            }
            return;
        }
        // Long 等整数类型可直接按安全整数边界判断。
        long integerValue = value.longValue();
        if (integerValue >= MIN_SAFE_INTEGER && integerValue <= MAX_SAFE_INTEGER) {
            super.serialize(value, gen, provider);
        } else {
            gen.writeString(value.toString());
        }
    }
}
