package top.minesunshineone.hyperprotect.cleanup;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** Immutable, validated target for the cleanup engine. Tables are logical names without a prefix. */
public record CleanupRule(String name, List<String> tables, Duration retain, String actorMode,
        List<String> actors, List<String> excludeActors, List<String> worlds) {

    public CleanupRule {
        tables = List.copyOf(tables);
        actors = List.copyOf(actors);
        excludeActors = List.copyOf(excludeActors);
        worlds = List.copyOf(worlds);
        if (name == null || name.isBlank() || name.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("name 必须是非空且不含空格的规则名");
        }
        if (tables.isEmpty() || !CleanupEngine.EVENT_TABLES.containsAll(tables)) {
            throw new IllegalArgumentException("tables 不能为空且只能包含事件表：" + CleanupEngine.EVENT_TABLES);
        }
        if (retain == null || retain.isZero() || retain.isNegative()) {
            throw new IllegalArgumentException("retain 必须为正时长");
        }
        if (!Set.of("all", "only", "non-player").contains(actorMode) || actorMode.equals("only") && actors.isEmpty()) {
            throw new IllegalArgumentException("actor-mode 应为 all、non-player 或 only（only 需要非空 actors）");
        }
        for (List<String> filters : List.of(actors, excludeActors)) {
            for (String filter : filters) {
                int star = filter.indexOf('*');
                if (filter.isBlank() || star >= 0 && (star == 0 || star != filter.length() - 1)) {
                    throw new IllegalArgumentException("actor 名称不能为空；通配符只支持非空前缀加 *");
                }
            }
        }
    }
}
