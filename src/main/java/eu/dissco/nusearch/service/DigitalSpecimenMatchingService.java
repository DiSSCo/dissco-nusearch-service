package eu.dissco.nusearch.service;

import eu.dissco.nusearch.client.MatchingClient;
import eu.dissco.nusearch.domain.DigitalSpecimenEvent;
import eu.dissco.nusearch.domain.IdentificationMatchKey;
import eu.dissco.nusearch.domain.request.ClassificationQuery;
import eu.dissco.nusearch.domain.request.NameUsageQuery;
import eu.dissco.nusearch.domain.response.MatchType;
import eu.dissco.nusearch.domain.response.NameUsageMatch;
import eu.dissco.nusearch.domain.response.RankedName;
import eu.dissco.nusearch.domain.response.Usage;
import eu.dissco.nusearch.property.ApplicationProperties;
import eu.dissco.nusearch.schema.*;
import eu.dissco.nusearch.schema.Agent.Type;
import eu.dissco.nusearch.schema.DigitalSpecimen.OdsTopicDiscipline;
import eu.dissco.nusearch.schema.Identifier.DctermsType;
import eu.dissco.nusearch.schema.Identifier.OdsGupriLevel;
import eu.dissco.nusearch.schema.Identifier.OdsIdentifierStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.gbif.nameparser.api.NameParser;
import org.gbif.nameparser.api.ParseResult;
import org.gbif.nameparser.api.ParsedName;
import org.gbif.nameparser.api.Rank;
import org.gbif.nameparser.util.RankUtils;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static eu.dissco.nusearch.schema.DigitalSpecimen.OdsTopicDiscipline.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class DigitalSpecimenMatchingService {

	private static final String COL_URI = "https://www.catalogueoflife.org/data/taxon/";

	private static final List<String> FOSSIL_BASIS_OF_RECORD = List.of("FOSSILSPECIMEN", "FOSSIL SPECIMEN", "FOSSIL");

	private static final List<String> EXTRATERRESTRIAL_BASIS_OF_RECORD = List.of("METEORITE", "METEORITESPECIMEN",
			"METEORITE SPECIMEN");

	private static final List<String> EARTH_SYSTEM_BASIS_OF_RECORD = List.of("ROCK", "MINERAL", "ROCKSPECIMEN",
			"ROCK SPECIMEN", "MINERALSPECIMEN", "MINERAL SPECIMEN");

	private static final String COL_RELATION_OF_RESOURCE = "hasCOLID";

	private static final Set<OdsTopicDiscipline> BIO_TOPIC_DISCIPLINES = Set.of(MICROBIOLOGY, ANTHROPOLOGY, BOTANY,
			ZOOLOGY, PALAEONTOLOGY, OTHER_BIODIVERSITY, ECOLOGY, UNCLASSIFIED);

	private static final Set<MatchType> CONFIDENT_MATCH_TYPES = EnumSet.of(MatchType.EXACT, MatchType.VARIANT);

	// matching-ws accepts at most 1000 queries per call
	private static final int MAX_QUERIES_PER_CALL = 1000;

	private final MatchingClient client;

	private final NameParser nameParser;

	private final RabbitMqPublisherService publisherService;

	private final ApplicationProperties properties;

	private NameUsageQuery mapTaxonIdentification(TaxonIdentification taxonIdentification) {
		log.debug("Handling taxon identification: {}", taxonIdentification);
		var specimenName = taxonIdentification.getDwcScientificName();
		if (specimenName == null || specimenName.isBlank()) {
			specimenName = taxonIdentification.getDwcAcceptedNameUsage();
		}
		if (specimenName == null || specimenName.isBlank()) {
			log.debug("No name to match in taxon identification: {}", taxonIdentification);
			return null;
		}
		return toQuery(taxonIdentification, specimenName);
	}

	private static NameUsageQuery toQuery(TaxonIdentification taxonIdentification, String specimenName) {
		return NameUsageQuery.builder()
			.scientificName(specimenName)
			.authorship(taxonIdentification.getDwcScientificNameAuthorship())
			.genericName(taxonIdentification.getDwcGenericName())
			.specificEpithet(taxonIdentification.getDwcSpecificEpithet())
			.infraSpecificEpithet(taxonIdentification.getDwcInfraspecificEpithet())
			.rank(parseRank(taxonIdentification.getDwcTaxonRank()))
			.classification(ClassificationQuery.builder()
				.kingdom(taxonIdentification.getDwcKingdom())
				.phylum(taxonIdentification.getDwcPhylum())
				.clazz(taxonIdentification.getDwcClass())
				.order(taxonIdentification.getDwcOrder())
				.superfamily(taxonIdentification.getDwcSuperfamily())
				.family(taxonIdentification.getDwcFamily())
				.subfamily(taxonIdentification.getDwcSubfamily())
				.tribe(taxonIdentification.getDwcTribe())
				.subtribe(taxonIdentification.getDwcSubtribe())
				.genus(taxonIdentification.getDwcGenus())
				.subgenus(taxonIdentification.getDwcSubgenus())
				.build())
			.strict(false)
			.verbose(false)
			.build();
	}

	private static boolean isConfidentMatch(NameUsageMatch match) {
		return match.diagnostics() != null && CONFIDENT_MATCH_TYPES.contains(match.diagnostics().matchType());
	}

	static Rank parseRank(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		var normalised = value.trim().toUpperCase().replace(' ', '_');
		try {
			return Rank.valueOf(normalised);
		}
		catch (IllegalArgumentException _) {
			return RankUtils.inferRank(value.trim());
		}
	}

	private static void setTaxonRanks(TaxonIdentification taxonIdentification, List<RankedName> classification) {
		if (classification == null) {
			return;
		}
		for (var rankedName : classification) {
			if (rankedName.rank() == null) {
				continue;
			}
			var name = rankedName.name();
			switch (rankedName.rank()) {
				case KINGDOM -> taxonIdentification.setDwcKingdom(name);
				case PHYLUM -> taxonIdentification.setDwcPhylum(name);
				case CLASS -> taxonIdentification.setDwcClass(name);
				case ORDER -> taxonIdentification.setDwcOrder(name);
				case SUPERFAMILY -> taxonIdentification.setDwcSuperfamily(name);
				case FAMILY -> taxonIdentification.setDwcFamily(name);
				case SUBFAMILY -> taxonIdentification.setDwcSubfamily(name);
				case GENUS -> taxonIdentification.setDwcGenus(name);
				case SUBGENUS -> taxonIdentification.setDwcSubgenus(name);
				case TRIBE -> taxonIdentification.setDwcTribe(name);
				case SUBTRIBE -> taxonIdentification.setDwcSubtribe(name);
				default -> log.debug("Cannot map rank to dwc field: {}", rankedName.rank());
			}
		}
	}

	private static Usage determineAcceptedUsage(NameUsageMatch match) {
		return match.acceptedUsage() != null ? match.acceptedUsage() : match.usage();
	}

	private static Set<String> colIdList(DigitalSpecimenEvent event) {
		return event.digitalSpecimenWrapper()
			.attributes()
			.getOdsHasEntityRelationships()
			.stream()
			.filter(er -> COL_RELATION_OF_RESOURCE.equals(er.getDwcRelationshipOfResource()))
			.map(EntityRelationship::getDwcRelatedResourceID)
			.collect(Collectors.toSet());
	}

	private static boolean isTaxResolutionNeeded(DigitalSpecimenEvent event) {
		var ds = event.digitalSpecimenWrapper().attributes();
		return BIO_TOPIC_DISCIPLINES.contains(ds.getOdsTopicDiscipline());
	}

	private static Identification retrieveAcceptedIdentification(DigitalSpecimen ds) {
		if (ds.getOdsHasIdentifications() != null && !ds.getOdsHasIdentifications().isEmpty()) {
			if (ds.getOdsHasIdentifications().size() == 1) {
				return ds.getOdsHasIdentifications().getFirst();
			}
			for (var identification : ds.getOdsHasIdentifications()) {
				if (Boolean.TRUE.equals(identification.getOdsIsVerifiedIdentification())) {
					return identification;
				}
			}
		}
		return null;
	}

	private static void setUpdatedSpecimenName(DigitalSpecimenEvent event) {
		var acceptedIdentification = retrieveAcceptedIdentification(event.digitalSpecimenWrapper().attributes());
		if (acceptedIdentification != null && acceptedIdentification.getOdsHasTaxonIdentifications() != null
				&& !acceptedIdentification.getOdsHasTaxonIdentifications().isEmpty()) {
			event.digitalSpecimenWrapper()
				.attributes()
				.setOdsSpecimenName(
						acceptedIdentification.getOdsHasTaxonIdentifications().getFirst().getDwcScientificName());
		}
	}

	private static void setUpdatedTopicDiscipline(DigitalSpecimenEvent event) {
		var ds = event.digitalSpecimenWrapper().attributes();
		var basisOfRecord = ds.getDwcBasisOfRecord();
		var acceptedIdentification = retrieveAcceptedIdentification(ds);
		if (acceptedIdentification != null && acceptedIdentification.getOdsHasTaxonIdentifications() != null
				&& !acceptedIdentification.getOdsHasTaxonIdentifications().isEmpty()) {
			ds.setOdsTopicDiscipline(getDiscipline(basisOfRecord,
					acceptedIdentification.getOdsHasTaxonIdentifications().getFirst().getDwcKingdom()));
		}
		else {
			ds.setOdsTopicDiscipline(getDiscipline(basisOfRecord, null));
		}
	}

	private static OdsTopicDiscipline getDiscipline(String basisOfRecord, String kingdom) {
		if (basisOfRecord == null) {
			return UNCLASSIFIED;
		}
		var harmonisedBasisOfRecord = basisOfRecord.trim().toUpperCase();
		if (FOSSIL_BASIS_OF_RECORD.contains(harmonisedBasisOfRecord)) {
			return PALAEONTOLOGY;
		}
		else if (EXTRATERRESTRIAL_BASIS_OF_RECORD.contains(harmonisedBasisOfRecord)) {
			return OdsTopicDiscipline.ASTROGEOLOGY;
		}
		else if (EARTH_SYSTEM_BASIS_OF_RECORD.contains(harmonisedBasisOfRecord)) {
			return OdsTopicDiscipline.GEOLOGY;
		}
		else if (kingdom == null) {
			return UNCLASSIFIED;
		}
		return switch (kingdom.trim().toUpperCase()) {
			case "ANIMALIA" -> ZOOLOGY;
			case "PLANTAE" -> BOTANY;
			case "BACTERIA" -> MICROBIOLOGY;
			default -> UNCLASSIFIED;
		};
	}

	public void handleMessages(List<DigitalSpecimenEvent> events) {
		log.info("Received a batch of {} events", events.size());
		var queryMap = new LinkedHashMap<IdentificationMatchKey, List<NameUsageQuery>>();
		var eventsToResolve = new ArrayList<DigitalSpecimenEvent>();
		for (int i = 0; i < events.size(); i++) {
			var event = events.get(i);
			if (isTaxResolutionNeeded(event)) {
				eventsToResolve.add(event);
				collectQueries(event, i, queryMap);
			}
			else {
				log.debug("Skipping taxonomic resolution for event: {} with topicDisciplines: {}",
						event.digitalSpecimenWrapper().physicalSpecimenID(),
						event.digitalSpecimenWrapper().attributes().getDwcBasisOfRecord());
			}
		}
		var matchedUsages = matchAll(queryMap);
		applyMatches(events, matchedUsages);
		eventsToResolve.forEach(event -> {
			setUpdatedSpecimenName(event);
			setUpdatedTopicDiscipline(event);
		});
		events.forEach(publisherService::sendMessage);
		log.info("Processed {} events", events.size());
	}

	/**
	 * Applies the taxonomic match to the Digital Specimen based on the position of the
	 * event and identification This means adding a new Identification for each match, if
	 * the match is a confident match It will then switch the isVerifiedIdentification if
	 * needed and add the ER to COL
	 */
	private void applyMatches(List<DigitalSpecimenEvent> events,
			Map<IdentificationMatchKey, List<NameUsageMatch>> matchedUsages) {
		matchedUsages.forEach((key, nameMatches) -> {
			var event = events.get(key.event());
			var identifications = event.digitalSpecimenWrapper().attributes().getOdsHasIdentifications();
			var sourceIdentification = identifications.get(key.identification());
			if (nameMatches.stream().allMatch(DigitalSpecimenMatchingService::isConfidentMatch)) {
				var preferred = isPreferred(sourceIdentification, identifications);
				var colIdentification = createColIdentification(sourceIdentification, nameMatches);
				if (preferred) {
					colIdentification.setOdsIsVerifiedIdentification(Boolean.TRUE);
					sourceIdentification.setOdsIsVerifiedIdentification(Boolean.FALSE);
				}
				addEntityRelationships(event, nameMatches);
				identifications.add(colIdentification);
			}
			else {
				log.debug("No confident match {} for sourceIdentification {} of specimen {}",
						nameMatches.stream()
							.map(nm -> nm.diagnostics() != null ? nm.diagnostics().matchType() : "empty")
							.toList(),
						sourceIdentification, event.digitalSpecimenWrapper().attributes().getOdsPhysicalSpecimenID());
			}
		});
	}

	private boolean isPreferred(Identification sourceIdentification, List<Identification> identifications) {
		var verified = sourceIdentification.getOdsIsVerifiedIdentification();
		if (verified != null) {
			return verified;
		}
		return identifications.size() == 1;
	}

	private Identification createColIdentification(Identification sourceIdentification,
			List<NameUsageMatch> nameMatch) {
		var colIdentification = new Identification().withId(sourceIdentification.getId())
			.withType(sourceIdentification.getType())
			.withDwcIdentificationID(sourceIdentification.getDwcIdentificationID())
			.withOdsIdentificationType(sourceIdentification.getOdsIdentificationType())
			.withDwcTypeStatus(sourceIdentification.getDwcTypeStatus())
			.withDwcVerbatimIdentification(sourceIdentification.getDwcVerbatimIdentification())
			.withDwcDateIdentified(sourceIdentification.getDwcDateIdentified())
			.withDwcIdentificationRemarks(sourceIdentification.getDwcIdentificationRemarks())
			.withOdsIsVerifiedIdentification(sourceIdentification.getOdsIsVerifiedIdentification())
			.withDwcIdentificationQualifier(sourceIdentification.getDwcIdentificationQualifier())
			.withOdsHasAgents(new ArrayList<>(sourceIdentification.getOdsHasAgents()))
			.withOdsHasCitations(new ArrayList<>(sourceIdentification.getOdsHasCitations()))
			.withOdsHasTaxonIdentifications(createColTaxon(nameMatch));
		colIdentification.getOdsHasAgents().add(getNameMatchingAgent());
		return colIdentification;
	}

	private Map<IdentificationMatchKey, List<NameUsageMatch>> matchAll(
			LinkedHashMap<IdentificationMatchKey, List<NameUsageQuery>> pendingMatches) {
		var queries = pendingMatches.values().stream().flatMap(List::stream).toList();
		var results = new ArrayList<NameUsageMatch>(queries.size());
		for (int start = 0; start < queries.size(); start += MAX_QUERIES_PER_CALL) {
			var chunk = queries.subList(start, Math.min(start + MAX_QUERIES_PER_CALL, queries.size()));
			var chunkResults = client.getNameMatches(chunk);
			if (chunkResults.size() != chunk.size()) {
				throw new IllegalStateException("Matching service returned " + chunkResults.size()
						+ " chunkResults for " + chunk.size() + " queries");
			}
			results.addAll(chunkResults);
		}
		return connectMatches(pendingMatches, results);
	}

	private LinkedHashMap<IdentificationMatchKey, List<NameUsageMatch>> connectMatches(
			LinkedHashMap<IdentificationMatchKey, List<NameUsageQuery>> pendingMatches, List<NameUsageMatch> results) {
		var matches = new LinkedHashMap<IdentificationMatchKey, List<NameUsageMatch>>();
		var offset = 0;
		for (var entry : pendingMatches.entrySet()) {
			var size = entry.getValue().size();
			matches.put(entry.getKey(), results.subList(offset, offset + size));
			offset += size;
		}
		return matches;
	}

	/**
	 * Creates the NameUsageQuery when there are valid non already matched
	 * identifications. The queries are added to a map where the position of the event and
	 * the identification are the key. As one identification can have multiple taxon
	 * identifications this is a list of queries. If there is already an existing COL
	 * identification on the specimen we will skip the specimen
	 */
	private void collectQueries(DigitalSpecimenEvent event, int eventKey,
			LinkedHashMap<IdentificationMatchKey, List<NameUsageQuery>> queryMap) {
		var identifications = event.digitalSpecimenWrapper().attributes().getOdsHasIdentifications();
		if (identifications == null) {
			log.debug("{} contains no identifications that need to be resolved",
					event.digitalSpecimenWrapper().physicalSpecimenID());
			return;
		}
		if (identifications.stream().anyMatch(this::isColIdentification)) {
			log.debug("{} already contains a COL identification, skipping taxonomic resolution",
					event.digitalSpecimenWrapper().physicalSpecimenID());
			return;
		}
		for (int identificationKey = 0; identificationKey < identifications.size(); identificationKey++) {
			var identification = identifications.get(identificationKey);
			var queries = matchIdentification(identification);
			if (!queries.isEmpty()) {
				queryMap.put(new IdentificationMatchKey(eventKey, identificationKey), queries);
			}
		}
	}

	private List<NameUsageQuery> matchIdentification(Identification identification) {
		var taxonIdentifications = identification.getOdsHasTaxonIdentifications();
		if (taxonIdentifications != null) {
			var queries = taxonIdentifications.stream().map(this::mapTaxonIdentification).toList();
			if (queries.stream().anyMatch(Objects::isNull)) {
				log.debug("No valid specimen name for at least one taxon identification, skipping identification");
				return List.of();
			}
			return queries;
		}
		return List.of();
	}

	private boolean isColIdentification(Identification identification) {
		if (identification.getOdsHasTaxonIdentifications() == null
				|| identification.getOdsHasTaxonIdentifications().isEmpty()) {
			return false;
		}
		return identification.getOdsHasTaxonIdentifications()
			.stream()
			.allMatch(ti -> ti.getDwcTaxonID() != null && ti.getDwcTaxonID().startsWith(COL_URI));
	}

	private List<TaxonIdentification> createColTaxon(List<NameUsageMatch> matches) {
		return matches.stream().map(match -> {
			var usage = determineAcceptedUsage(match);
			var taxonIdentification = new TaxonIdentification();
			taxonIdentification.setDwcNamePublishedInYear(publishedInYear(usage));
			taxonIdentification.setDwcInfragenericEpithet(usage.infragenericEpithet());
			taxonIdentification.setDwcInfraspecificEpithet(usage.infraspecificEpithet());
			taxonIdentification.setDwcSpecificEpithet(usage.specificEpithet());
			taxonIdentification.setDwcGenericName(usage.genericName());
			setTaxonRanks(taxonIdentification, match.classification());
			taxonIdentification.setDwcTaxonID(COL_URI + usage.key());
			taxonIdentification.setId(COL_URI + usage.key());
			// matching-ws leaves the status of the accepted usage empty
			taxonIdentification.setDwcTaxonomicStatus(match.acceptedUsage() != null ? "ACCEPTED" : usage.status());
			taxonIdentification.setDwcScientificName(usage.name());
			taxonIdentification.setOdsScientificNameHTMLLabel(usage.formattedName());
			taxonIdentification.setDwcScientificNameAuthorship(usage.authorship());
			taxonIdentification.setDwcTaxonRank(usage.rank() != null ? usage.rank().name() : null);
			return taxonIdentification;
		}).toList();
	}

	/**
	 * The year of the combination authorship, parsed with the same parser version as
	 * matching-ws so the result is the same one GBIF would give.
	 */
	private String publishedInYear(Usage usage) {
		if (usage == null || usage.name() == null || usage.name().isEmpty()) {
			return null;
		}
		var result = nameParser.parse(usage.name(), null, usage.rank(), usage.code());
		ParsedName parsedName = result instanceof ParseResult.Informal informal ? informal.toParsedName()
				: result.parsed().orElse(null);
		return parsedName != null ? parsedName.getCombinationAuthorship().getYear() : null;
	}

	private void addEntityRelationships(DigitalSpecimenEvent event, List<NameUsageMatch> matchedUsages) {
		var existingColIds = colIdList(event);
		matchedUsages.stream()
			.map(DigitalSpecimenMatchingService::determineAcceptedUsage)
			.filter(usage -> !existingColIds.contains(usage.key()))
			.collect(Collectors.toMap(Usage::key, usage -> usage, (existing, _) -> existing, LinkedHashMap::new))
			.values()
			.forEach(usage -> addEntityRelationship(usage, event));
	}

	private void addEntityRelationship(Usage usage, DigitalSpecimenEvent event) {
		event.digitalSpecimenWrapper()
			.attributes()
			.getOdsHasEntityRelationships()
			.add(new EntityRelationship().withType("ods:EntityRelationship")
				.withDwcRelationshipEstablishedDate(Date.from(Instant.now()))
				.withDwcRelationshipOfResource(COL_RELATION_OF_RESOURCE)
				.withOdsRelatedResourceURI(URI.create(COL_URI + usage.key()))
				.withDwcRelatedResourceID(usage.key())
				.withOdsHasAgents(List.of(getNameMatchingAgent())));
	}

	private Agent getNameMatchingAgent() {
		return new Agent().withType(Type.SCHEMA_SOFTWARE_APPLICATION)
			.withId(properties.getPid())
			.withSchemaIdentifier(properties.getPid())
			.withSchemaName(properties.getName())
			.withOdsHasRoles(List.of(new OdsHasRole().withSchemaRoleName("taxon-resolver").withType("schema:Role")))
			.withOdsHasIdentifiers(List.of(new Identifier().withId(properties.getPid())
				.withType("ods:Identifier")
				.withDctermsType(DctermsType.DOI)
				.withDctermsTitle("DOI")
				.withOdsIsPartOfLabel(false)
				.withOdsGupriLevel(OdsGupriLevel.GLOBALLY_UNIQUE_STABLE_PERSISTENT_RESOLVABLE_FDO_COMPLIANT)
				.withOdsIdentifierStatus(OdsIdentifierStatus.PREFERRED)
				.withDctermsIdentifier(properties.getPid())));
	}

}
