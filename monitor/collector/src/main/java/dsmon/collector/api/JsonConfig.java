package dsmon.collector.api;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import java.io.IOException;
import java.math.BigDecimal;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Compact JSON. Doubles are written in plain notation
 * (Jackson would emit 1.7950557635502133E9 for epoch seconds; the API emits 1795055763.5502133).
 */
@Configuration
public class JsonConfig {
    static class PlainDouble extends StdSerializer<Double> {
        PlainDouble() {
            super(Double.class);
        }

        @Override
        public void serialize(Double v, JsonGenerator g, SerializerProvider p) throws IOException {
            double d = v;
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                g.writeNull();
                return;
            }
            String s = Double.toString(d);
            if (s.indexOf('E') >= 0) {
                s = new BigDecimal(s).toPlainString();
                if (s.indexOf('.') < 0) s += ".0";
            }
            g.writeNumber(s); // raw numeric text
        }
    }

    @Bean
    @Primary
    public ObjectMapper objectMapper() {
        ObjectMapper m = new ObjectMapper();
        SimpleModule mod = new SimpleModule();
        mod.addSerializer(Double.class, new PlainDouble());
        mod.addSerializer(double.class, new PlainDouble());
        m.registerModule(mod);
        return m;
    }
}
