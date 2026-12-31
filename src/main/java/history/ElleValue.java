package history;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;
import java.util.stream.Collectors;

/** Value model for Elle histories: append singleton lastElement or observed element list. */
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@AllArgsConstructor
public class ElleValue {
        @EqualsAndHashCode.Include
        Integer lastElement;

        @EqualsAndHashCode.Include
        List<Integer> list;

        @Override
        public String toString() {
            if (list == null) {
                return String.format("ElleAppend(%d)", lastElement);
            } else {
                return String.format("ElleList(%s)", list);
            }
        }

        public String toEdn() {
            if (list == null) {
                return String.format("%d", lastElement);
            } else {
                return String.format("[%s]", list.stream().map(Object::toString).collect(Collectors.joining(" ")));
            }
        }
}
