package com.onec.log.starter;

import static com.onec.log.starter.ExportersManagerAutoConfiguration.EXPORT_STORAGE_FACTORY;

import com.onec.log.manager.StorageFactory;

import java.util.List;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

/**
 * Keeps exactly one primary {@link StorageFactory} definition in the context so that both documented
 * ways of overriding the export factory work in every backend combination (ADR-0003).
 *
 * <p>The starter owns the bean named
 * {@value ExportersManagerAutoConfiguration#EXPORT_STORAGE_FACTORY} and marks it {@code @Primary};
 * this post-processor adjusts that flag once every bean definition is known:
 *
 * <ul>
 *   <li>another {@link StorageFactory} definition is primary while the export factory is the
 *       starter's own — that is the application's {@code @Bean @Primary} factory, so the starter steps
 *       aside and clears its own flag. Leaving both would fail the context with
 *       {@code NoUniqueBeanDefinitionException: more than one 'primary' bean found}, which is exactly
 *       the defect of issue #43;</li>
 *   <li>no other definition is primary and the export factory is not primary either — the application
 *       replaced the starter bean by name (the starter backs off via
 *       {@code @ConditionalOnMissingBean(name = ...)}) and rarely annotates the replacement. Marking
 *       it primary is what makes the replacement win over the per-backend factories, which stay in the
 *       context and would otherwise be picked by {@code @Order};</li>
 *   <li>both at once — the application declared the export factory by name <em>and</em> another
 *       {@code @Primary} factory. The flag cannot be granted to the name without colliding with the
 *       annotation, so the named bean stays inert and the annotated one is used. This is the only case
 *       where an override the application declared does not win, and the one place where
 *       docs/EXTENSION_POINTS.md ("the starter marks the bean with this name primary") does not hold,
 *       so it is a warning rather than something passed over in silence.</li>
 * </ul>
 *
 * <p>Detecting the application's factory by "some other definition is primary" needs no list of known
 * starter bean names, but it does rest on the invariant that no starter factory except the export
 * factory is primary; {@code StorageFactoryExtensionPointTest} holds it.
 *
 * <p><strong>Limit.</strong> Candidates are matched without eager initialization, so a {@code @Primary}
 * {@link org.springframework.beans.factory.FactoryBean} whose product type cannot be determined without
 * creating it stays invisible here and would still collide with the export factory. The overrides
 * docs/EXTENSION_POINTS.md documents — a plain {@code @Bean} method or a scanned component — are
 * matched by their declared type and unaffected.
 *
 * <p>All three branches log. The multi-backend warning in
 * {@code ExportersManagerAutoConfiguration#exportersManager} names the elected factory but not why it
 * was elected, so these lines are the only account of where the primary flag ended up.
 */
class StorageFactoryPrimaryPostProcessor implements BeanFactoryPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(StorageFactoryPrimaryPostProcessor.class);

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        if (!beanFactory.containsBeanDefinition(EXPORT_STORAGE_FACTORY)) {
            return;
        }
        BeanDefinition exportFactory = beanFactory.getBeanDefinition(EXPORT_STORAGE_FACTORY);
        List<String> otherPrimaries = otherPrimaryStorageFactories(beanFactory);

        if (!otherPrimaries.isEmpty()) {
            if (exportFactory.isPrimary()) {
                exportFactory.setPrimary(false);
                log.info("Application-declared @Primary StorageFactory {} takes over the export factory; "
                        + "bean '{}' is no longer primary", otherPrimaries, EXPORT_STORAGE_FACTORY);
            } else {
                // Both documented overrides at once, and the flag cannot be granted to the named one
                // without colliding with the annotated one. @Primary wins, the named bean is inert, and
                // saying so is the whole point: docs/EXTENSION_POINTS.md promises the starter marks the
                // bean with this name primary, and here it deliberately does not.
                log.warn("Bean '{}' is declared by the application but is not used for export: "
                        + "@Primary StorageFactory {} outranks it. Keep a single override: drop that "
                        + "factory, or move its @Primary onto '{}' — a second @Primary of this type "
                        + "would fail the context instead.",
                        EXPORT_STORAGE_FACTORY, otherPrimaries, EXPORT_STORAGE_FACTORY);
            }
            return;
        }
        if (!exportFactory.isPrimary()) {
            exportFactory.setPrimary(true);
            log.info("Bean '{}' is declared by the application; marking it primary so that it is used "
                    + "for export ahead of the enabled backends", EXPORT_STORAGE_FACTORY);
        }
    }

    // allowEagerInit=false: the flag is decided from bean definitions, and instantiating factories from
    // a BeanFactoryPostProcessor would pre-empt bean post-processing for them.
    private static List<String> otherPrimaryStorageFactories(ConfigurableListableBeanFactory beanFactory) {
        return Stream.of(beanFactory.getBeanNamesForType(StorageFactory.class, true, false))
                .filter(name -> !EXPORT_STORAGE_FACTORY.equals(name))
                .filter(beanFactory::containsBeanDefinition)
                .filter(name -> beanFactory.getBeanDefinition(name).isPrimary())
                .toList();
    }
}
