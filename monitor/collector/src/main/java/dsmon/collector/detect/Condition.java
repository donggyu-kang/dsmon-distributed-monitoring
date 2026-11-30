package dsmon.collector.detect;

import java.util.Map;

/** A rule hit with evidence (one tick); incidents are created from conditions by the hysteresis filter. */
public class Condition {
    public final String key, entity, etype, rule, severity, state, title;
    public Map<String, Object> evidence;
    public String causedBy;

    public Condition(String entity, String etype, String rule, String severity, String state, String title,
                     Map<String, Object> evidence, String causedBy) {
        this.key = etype + ":" + entity + "|" + rule;
        this.entity = entity;
        this.etype = etype;
        this.rule = rule;
        this.severity = severity;
        this.state = state;
        this.title = title;
        this.evidence = evidence;
        this.causedBy = causedBy;
    }

    public Condition(String entity, String etype, String rule, String severity, String state, String title,
                     Map<String, Object> evidence) {
        this(entity, etype, rule, severity, state, title, evidence, null);
    }
}
