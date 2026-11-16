package org.protege.editor.owl.model.cache;

import org.protege.editor.owl.model.OWLModelManager;
import org.protege.editor.owl.model.util.OWLDataTypeUtils;
import org.semanticweb.owlapi.model.*;
import org.semanticweb.owlapi.vocab.DublinCoreVocabulary;
import org.semanticweb.owlapi.vocab.OWLRDFVocabulary;

import java.util.*;


/**
 * Author: Matthew Horridge<br>
 * The University Of Manchester<br>
 * Medical Informatics Group<br>
 * Date: 21-Sep-2006<br><br>

 * matthew.horridge@cs.man.ac.uk<br>
 * www.cs.man.ac.uk/~horridgm<br><br>
 */
public class OWLEntityRenderingCacheImpl implements OWLEntityRenderingCache {

    private Map<String, OWLClass> owlClassMap = new HashMap<>();

    private Map<String, OWLObjectProperty> owlObjectPropertyMap = new HashMap<>();

    private Map<String, OWLDataProperty> owlDataPropertyMap = new HashMap<>();

    private Map<String, OWLAnnotationProperty> owlAnnotationPropertyMap = new HashMap<>();

    private Map<String, OWLNamedIndividual> owlIndividualMap = new HashMap<>();

    private Map<String, OWLDatatype> owlDatatypeMap = new HashMap<>();

    private Map<OWLEntity, String> entityRenderingMap = new HashMap<>();

    private OWLModelManager owlModelManager;

    private OWLOntologyChangeListener listener = changes -> processChanges(changes);


    public OWLEntityRenderingCacheImpl() {
    }


    public void setOWLModelManager(OWLModelManager owlModelManager) {
        this.owlModelManager = owlModelManager;
        owlModelManager.addOntologyChangeListener(listener);
    }


    private void processChanges(List<? extends OWLOntologyChange> changes) {
    	Set<OWLEntity> changedEntities = new HashSet<>();
        for (OWLOntologyChange change : changes) {
            if (change instanceof OWLAxiomChange) {
                OWLAxiomChange chg = (OWLAxiomChange) change;
                changedEntities.addAll(chg.getSignature());
            }
        }
        for (OWLEntity ent : changedEntities) {
            updateRendering(ent);
        }
    }


    public void rebuild() {
        clear();
        owlModelManager.getOWLEntityRenderer();
        OWLDataFactory factory = owlModelManager.getOWLDataFactory();

        // Prime all entity labels in one batch so the per-entity getRendering calls below are cache
        // hits rather than one Virtuoso round-trip each (~50 standard entities = ~19s over the VPN).
        Set<IRI> labelIris = new HashSet<>();
        labelIris.add(factory.getOWLThing().getIRI());
        labelIris.add(factory.getOWLNothing().getIRI());
        labelIris.add(factory.getOWLTopObjectProperty().getIRI());
        labelIris.add(factory.getOWLBottomObjectProperty().getIRI());
        labelIris.add(factory.getOWLTopDataProperty().getIRI());
        labelIris.add(factory.getOWLBottomDataProperty().getIRI());
        for (OWLOntology ont : owlModelManager.getOntologies()) {
            for (OWLObjectProperty p : ont.getObjectPropertiesInSignature()) labelIris.add(p.getIRI());
            for (OWLDataProperty p : ont.getDataPropertiesInSignature()) labelIris.add(p.getIRI());
            for (OWLIndividual ind : ont.getIndividualsInSignature()) {
                if (!ind.isAnonymous()) labelIris.add(ind.asOWLNamedIndividual().getIRI());
            }
            for (OWLAnnotationProperty p : ont.getAnnotationPropertiesInSignature()) labelIris.add(p.getIRI());
        }
        for (IRI iri : OWLRDFVocabulary.BUILT_IN_AP_IRIS) labelIris.add(iri);
        for (DublinCoreVocabulary v : DublinCoreVocabulary.values()) labelIris.add(v.getIRI());
        for (OWLDatatype dt : new OWLDataTypeUtils(owlModelManager.getOWLOntologyManager())
                .getKnownDatatypes(owlModelManager.getActiveOntologies())) {
            labelIris.add(dt.getIRI());
        }
        org.protege.editor.owl.model.triplestore.LazyLabelCache.getInstance().prefetch(labelIris);

        addRendering(factory.getOWLThing(), owlClassMap);
        addRendering(factory.getOWLNothing(), owlClassMap);
        addRendering(factory.getOWLTopObjectProperty(), owlObjectPropertyMap);
        addRendering(factory.getOWLBottomObjectProperty(), owlObjectPropertyMap);
        addRendering(factory.getOWLTopDataProperty(), owlDataPropertyMap);
        addRendering(factory.getOWLBottomDataProperty(), owlDataPropertyMap);

        for (OWLOntology ont : owlModelManager.getOntologies()) {
        	/**
            for (OWLClass cls : ont.getClassesInSignature()) {
                addRendering(cls, owlClassMap);
            }
             **/
                    
            for (OWLObjectProperty prop : ont.getObjectPropertiesInSignature()) {
                addRendering(prop, owlObjectPropertyMap);
            }
            for (OWLDataProperty prop : ont.getDataPropertiesInSignature()) {
                addRendering(prop, owlDataPropertyMap);
            }
            for (OWLIndividual ind : ont.getIndividualsInSignature()) {
                if (!ind.isAnonymous()){
                    addRendering(ind.asOWLNamedIndividual(), owlIndividualMap);
                }
            }
            for (OWLAnnotationProperty prop : ont.getAnnotationPropertiesInSignature()) {
                addRendering(prop, owlAnnotationPropertyMap);
            }
        }

        // standard annotation properties        
        for (IRI uri : OWLRDFVocabulary.BUILT_IN_AP_IRIS){
            addRendering(factory.getOWLAnnotationProperty(uri), owlAnnotationPropertyMap);
        }

        // Dublin Core
        for(DublinCoreVocabulary vocabulary : DublinCoreVocabulary.values()) {
            addRendering(factory.getOWLAnnotationProperty(vocabulary.getIRI()), owlAnnotationPropertyMap);
        }

        // datatypes
        final OWLDataTypeUtils datatypeUtils = new OWLDataTypeUtils(owlModelManager.getOWLOntologyManager());
        for (OWLDatatype dt : datatypeUtils.getKnownDatatypes(owlModelManager.getActiveOntologies())) {
            addRendering(dt, owlDatatypeMap);
        }
    }


    public void dispose() {
        clear();
        owlModelManager.removeOntologyChangeListener(listener);
    }


    private void clear() {
        owlClassMap.clear();
        owlObjectPropertyMap.clear();
        owlDataPropertyMap.clear();
        owlAnnotationPropertyMap.clear();
        owlIndividualMap.clear();
        owlDatatypeMap.clear();
        entityRenderingMap.clear();
    }


    public OWLClass getOWLClass(String rendering) {
        return owlClassMap.get(rendering);
    }


    public OWLObjectProperty getOWLObjectProperty(String rendering) {
        return owlObjectPropertyMap.get(rendering);
    }


    public OWLDataProperty getOWLDataProperty(String rendering) {
        return owlDataPropertyMap.get(rendering);
    }


    public OWLAnnotationProperty getOWLAnnotationProperty(String rendering) {
        return owlAnnotationPropertyMap.get(rendering);
    }


    public OWLNamedIndividual getOWLIndividual(String rendering) {
        return owlIndividualMap.get(rendering);
    }


    public OWLDatatype getOWLDatatype(String rendering) {
        return owlDatatypeMap.get(rendering);
    }


    public String getRendering(OWLEntity owlEntity) {
    	/**
    	String res = entityRenderingMap.get(owlEntity);
    	if (res == null) {
    		addRendering((OWLClass)owlEntity, owlClassMap);
    	}
    	**/
    	return entityRenderingMap.get(owlEntity);
    }

    public OWLEntity getOWLEntity(String rendering, EntityType entityType) {
    	
    	if (entityType == null) {
    		return getOWLEntity(rendering);
    	}
    	
    	OWLEntity entity = null;
    	
    	if (entityType == EntityType.CLASS) {
    		entity = getOWLClass(rendering);
    	}
    	
    	if (entityType == EntityType.OBJECT_PROPERTY) {
    		entity = getOWLObjectProperty(rendering);
    	}
    	
    	if (entityType == EntityType.DATA_PROPERTY) {
    		entity = getOWLDataProperty(rendering);
    	}
    	
    	if (entityType == EntityType.NAMED_INDIVIDUAL) {
    		entity = getOWLIndividual(rendering);
    	}
    	
    	if (entityType == EntityType.DATATYPE) {
    		entity = getOWLDatatype(rendering);
    	}
    	
    	if (entityType == EntityType.ANNOTATION_PROPERTY) {
    		entity = getOWLAnnotationProperty(rendering);
    	}
    	return entity;
    }

    public OWLEntity getOWLEntity(String rendering) {
        // Examine in the order of class, property, individual
        OWLEntity entity = getOWLClass(rendering);
        if (entity != null) {
            return entity;
        }
        entity = getOWLObjectProperty(rendering);
        if (entity != null) {
            return entity;
        }
        entity = getOWLDataProperty(rendering);
        if (entity != null) {
            return entity;
        }
        entity = getOWLIndividual(rendering);
        if (entity != null) {
            return entity;
        }
        entity = getOWLDatatype(rendering);
        if (entity != null) {
            return entity;
        }
        entity = getOWLAnnotationProperty(rendering);
        if (entity != null) {
            return entity;
        }
        return null;
    }


    public void addRendering(OWLEntity owlEntity) {
        owlEntity.accept(new OWLEntityVisitor() {
            public void visit(OWLDataProperty entity) {
                addRendering(entity, owlDataPropertyMap);
            }

            public void visit(OWLObjectProperty entity) {
                addRendering(entity, owlObjectPropertyMap);
            }

            public void visit(OWLAnnotationProperty owlAnnotationProperty) {
                addRendering(owlAnnotationProperty, owlAnnotationPropertyMap);
            }

            public void visit(OWLNamedIndividual entity) {
                addRendering(entity, owlIndividualMap);
            }

            public void visit(OWLClass entity) {
                addRendering(entity, owlClassMap);
            }

            public void visit(OWLDatatype entity) {
                addRendering(entity, owlDatatypeMap);
            }
        });
    }


    private <T extends OWLEntity> void addRendering(T entity, Map<String, T> map) {
        if (!entityRenderingMap.containsKey(entity)) {
            String rendering = owlModelManager.getRendering(entity);
            map.put(rendering, entity);
            entityRenderingMap.put(entity, rendering);
        }
    }
    
    public void addClassRendering(OWLClass cl, String ren) {
    	owlClassMap.put(ren, cl);
    	entityRenderingMap.put(cl, ren);
    }


    public void removeRendering(OWLEntity owlEntity) {
        final String oldRendering = entityRenderingMap.get(owlEntity);
        entityRenderingMap.remove(owlEntity);

        owlEntity.accept(new OWLEntityVisitor() {

            public void visit(OWLClass entity) {
                owlClassMap.remove(oldRendering);
            }

            public void visit(OWLDataProperty entity) {
                owlDataPropertyMap.remove(oldRendering);
            }

            public void visit(OWLObjectProperty entity) {
                owlObjectPropertyMap.remove(oldRendering);
            }

            public void visit(OWLAnnotationProperty owlAnnotationProperty) {
                owlAnnotationPropertyMap.remove(oldRendering);
            }

            public void visit(OWLNamedIndividual entity) {
                owlIndividualMap.remove(oldRendering);
            }

            public void visit(OWLDatatype entity) {
                owlDatatypeMap.remove(oldRendering);
            }
        });
    }


    public void updateRendering(final OWLEntity ent) {
        boolean updateRendering = false;
        for (OWLOntology ont : owlModelManager.getActiveOntologies()) {
            if (ont.containsEntityInSignature(ent)) {
                updateRendering = true;
                break;
            }
        }
        removeRendering(ent); // always remove the old rendering
        if (updateRendering) {
            addRendering(ent);
        }
    }


    public Set<String> getOWLClassRenderings() {
        return owlClassMap.keySet();
    }


    public Set<String> getOWLObjectPropertyRenderings() {
        return owlObjectPropertyMap.keySet();
    }


    public Set<String> getOWLDataPropertyRenderings() {
        return owlDataPropertyMap.keySet();
    }


    public Set<String> getOWLAnnotationPropertyRenderings() {
        return owlAnnotationPropertyMap.keySet();
    }


    public Set<String> getOWLIndividualRenderings() {
        return owlIndividualMap.keySet();
    }


    public Set<String> getOWLDatatypeRenderings() {
        return owlDatatypeMap.keySet();
    }


    public Set<String> getOWLEntityRenderings() {
        Set<String> renderings = new HashSet<>(owlClassMap.size() +
                                                     owlObjectPropertyMap.size() +
                                                     owlDataPropertyMap.size() +
                                                     owlAnnotationPropertyMap.size() +
                                                     owlIndividualMap.size() +
                                                     owlDatatypeMap.size());
        renderings.addAll(owlClassMap.keySet());
        renderings.addAll(owlObjectPropertyMap.keySet());
        renderings.addAll(owlDataPropertyMap.keySet());
        renderings.addAll(owlAnnotationPropertyMap.keySet());
        renderings.addAll(owlIndividualMap.keySet());
        renderings.addAll(owlDatatypeMap.keySet());
        return renderings;
    }
}
