package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.io.Serializable;

/**
 * A field of a form.
 *
 * <p>Identified by <em>form plus field</em>, not by field alone: {@code form-schema.json} declares a
 * field id unique only <em>within</em> its form, and git-imported definitions use human slugs
 * ({@code approved}, {@code comment}) that repeat freely across forms. With the field id as the sole
 * key, saving a second form that reused one re-parented the existing row and the first form silently
 * lost the field.
 */
@Entity
@IdClass(FieldEntity.Key.class)
@Getter@Setter
@NoArgsConstructor@AllArgsConstructor
public class FieldEntity {

    @Id
    private String formId;

    @Id
    private String id;

    /** The question a person reads: free text, as long as the form's author wrote it (V13). */
    @Column(columnDefinition = "TEXT")
    private String label;

    private String dataType;

    private String stereotype;

    private boolean required;

    @Column(columnDefinition = "TEXT")
    private String description;

    /**
     * The field's choices, as the JSON array the definition declares — {@code [{"value":…,"label":…}]}.
     * Serialized rather than given a table of their own: options are read and written only as part
     * of the field that offers them, never queried, and a child table would mean a third composite
     * key and a third delete path for no query that exists. {@code form_execution_entity} stores its
     * variables and values the same way.
     */
    @Column(columnDefinition = "TEXT")
    private String options;

    /**
     * Where the field's choices are fetched from, as the JSON descriptor the definition declares.
     * Stored like {@link #options}, which it replaces, and for the same reasons.
     */
    @Column(columnDefinition = "TEXT")
    private String optionsSource;

    /**
     * Position within the form. Fields are an ordered list — the form renders them top to bottom —
     * and a plain {@code SELECT} returns rows in whatever order the database finds convenient, so
     * the order has to be stored to survive a round trip.
     */
    private int fieldOrder;

    /**
     * Whether the field only shows the process variable of the same id (see {@code Field.output}).
     * Declared last, after {@link #fieldOrder}, so the all-args constructor keeps its order for every
     * existing caller but this one value. Its column is not called {@code output}, a reserved word in
     * some databases.
     */
    @Column(name = "output_only", nullable = false)
    private boolean output;

    /**
     * What a display element is and shows ({@code Field.element}, {@code text}, {@code level},
     * {@code theme}, {@code tag}, {@code attributes}, {@code src}), as one JSON object; null for an
     * input field. Serialized like {@link #options} and for the same reasons. Declared last so the
     * all-args constructor keeps its order for every existing caller but this one value.
     */
    @Column(name = "display_element", columnDefinition = "TEXT")
    private String displayElement;

    /**
     * The row this entry shares with its neighbours ({@code Field.row}); null for an entry on a line of its
     * own. Its column is not called {@code row}, a reserved word in more than one database.
     */
    @Column(name = "layout_row")
    private String layoutRow;

    @Getter@Setter
    @NoArgsConstructor@AllArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        private String formId;
        private String id;
    }
}
