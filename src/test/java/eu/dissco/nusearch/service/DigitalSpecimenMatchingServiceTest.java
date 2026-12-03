package eu.dissco.nusearch.service;

import eu.dissco.nusearch.client.MatchingClient;
import eu.dissco.nusearch.domain.DigitalSpecimenEvent;
import eu.dissco.nusearch.domain.request.ClassificationQuery;
import eu.dissco.nusearch.domain.request.NameUsageQuery;
import eu.dissco.nusearch.domain.response.MatchType;
import eu.dissco.nusearch.property.ApplicationProperties;
import eu.dissco.nusearch.schema.*;
import eu.dissco.nusearch.schema.DigitalSpecimen.OdsTopicDiscipline;
import eu.dissco.nusearch.schema.Identifier.DctermsType;
import eu.dissco.nusearch.schema.Identifier.OdsIdentifierStatus;
import org.gbif.nameparser.api.Rank;
import org.gbif.nameparser.rust.NameParserRust;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;

import static eu.dissco.nusearch.TestUtils.*;
import static eu.dissco.nusearch.schema.Agent.Type.SCHEMA_SOFTWARE_APPLICATION;
import static eu.dissco.nusearch.schema.Identifier.OdsGupriLevel.GLOBALLY_UNIQUE_STABLE_PERSISTENT_RESOLVABLE_FDO_COMPLIANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

@ExtendWith(MockitoExtension.class)
class DigitalSpecimenMatchingServiceTest {

	private static final Instant DATE = Instant.parse("2024-02-14T09:23:24.000Z");

	private static final String COL_URI = "https://www.catalogueoflife.org/data/taxon/";

	private static final NameUsageQuery AA_BREVIS_QUERY = NameUsageQuery.builder()
		.scientificName("Aa brevis")
		.classification(new ClassificationQuery(null, null, null, "Asparagales", null, null, null, null, null, null,
				null, null))
		.strict(false)
		.verbose(false)
		.build();

	@Mock
	private MatchingClient client;

	@Mock
	private RabbitMqPublisherService publisherService;

	@Captor
	private ArgumentCaptor<DigitalSpecimenEvent> eventCaptor;

	@Captor
	private ArgumentCaptor<List<NameUsageQuery>> queryCaptor;

	private DigitalSpecimenMatchingService service;

	private MockedStatic<Instant> mockedInstant;

	private MockedStatic<Clock> mockedClock;

	static Stream<Arguments> publishedInYearCases() {
		return Stream.of(arguments("Myrosmodes brevis (Schltr.) Garay", "(Schltr.) Garay", null),
				arguments("Myrosmodes brevis Garay, 1977", "Garay, 1977", "1977"),
				arguments("Myrosmodes brevis (Schltr., 1920) Garay, 1977", "(Schltr., 1920) Garay, 1977", "1977"),
				arguments("Myrosmodes brevis (Schltr., 1920)", "(Schltr., 1920)", null));
	}

	static Stream<Arguments> topicDisciplineCases() {
		return Stream.of(arguments("PreservedSpecimen", "Plantae", OdsTopicDiscipline.BOTANY),
				arguments("PreservedSpecimen", "Animalia", OdsTopicDiscipline.ZOOLOGY),
				arguments("PreservedSpecimen", "Bacteria", OdsTopicDiscipline.MICROBIOLOGY),
				arguments("PreservedSpecimen", "Fungi", OdsTopicDiscipline.UNCLASSIFIED),
				arguments("FossilSpecimen", "Plantae", OdsTopicDiscipline.PALAEONTOLOGY),
				arguments(" fossil specimen ", "Plantae", OdsTopicDiscipline.PALAEONTOLOGY),
				arguments("Meteorite", "Plantae", OdsTopicDiscipline.ASTROGEOLOGY),
				arguments("RockSpecimen", "Plantae", OdsTopicDiscipline.GEOLOGY),
				arguments(null, "Plantae", OdsTopicDiscipline.UNCLASSIFIED));
	}

	private static DigitalSpecimen expectedDigitalSpecimen() {
		return new DigitalSpecimen().withOdsNormalisedPhysicalSpecimenID(NORMALISED_PHYSICAL_SPECIMEN_ID)
			.withOdsOrganisationID(INSTITUTION_ID)
			.withDwcBasisOfRecord("PreservedSpecimen")
			.withOdsTopicDiscipline(OdsTopicDiscipline.BOTANY)
			.withOdsSpecimenName("Myrosmodes brevis (Schltr.) Garay")
			.withOdsHasIdentifications(List.of(new Identification().withOdsIsVerifiedIdentification(false)
				.withOdsHasTaxonIdentifications(List
					.of(new TaxonIdentification().withDwcScientificName("Aa brevis").withDwcOrder("Asparagales"))),
					new Identification().withOdsIsVerifiedIdentification(true)
						.withOdsHasAgents(List.of(expectedAgent()))
						.withOdsHasTaxonIdentifications(List.of(expectedColTaxonIdentification()))))
			.withOdsHasEntityRelationships(List.of(expectedEntityRelationship()));
	}

	private static TaxonIdentification expectedColTaxonIdentification() {
		return new TaxonIdentification().withId(COL_URI + ACCEPTED_COL_ID)
			.withDwcTaxonID(COL_URI + ACCEPTED_COL_ID)
			.withDwcScientificName("Myrosmodes brevis (Schltr.) Garay")
			.withOdsScientificNameHTMLLabel("<i>Myrosmodes</i> <i>brevis</i> (Schltr.) Garay")
			.withDwcScientificNameAuthorship("(Schltr.) Garay")
			.withDwcTaxonRank("SPECIES")
			.withDwcKingdom("Plantae")
			.withDwcPhylum("Tracheophyta")
			.withDwcClass("Liliopsida")
			.withDwcOrder("Asparagales")
			.withDwcFamily("Orchidaceae")
			.withDwcGenus("Myrosmodes")
			.withDwcSpecificEpithet("brevis")
			.withDwcTaxonomicStatus("ACCEPTED")
			.withDwcGenericName("Myrosmodes");
	}

	private static EntityRelationship expectedEntityRelationship() {
		return new EntityRelationship().withType("ods:EntityRelationship")
			.withDwcRelationshipEstablishedDate(Date.from(DATE))
			.withDwcRelatedResourceID(ACCEPTED_COL_ID)
			.withDwcRelationshipOfResource("hasCOLID")
			.withOdsRelatedResourceURI(URI.create(COL_URI + ACCEPTED_COL_ID))
			.withOdsHasAgents(List.of(expectedAgent()));
	}

	private static Agent expectedAgent() {
		return new Agent().withType(SCHEMA_SOFTWARE_APPLICATION)
			.withId("https://doi.org/10.5281/zenodo.14380476")
			.withSchemaName("DiSSCo Name Usage Search Service")
			.withSchemaIdentifier("https://doi.org/10.5281/zenodo.14380476")
			.withOdsHasRoles(List.of(new OdsHasRole().withType("schema:Role").withSchemaRoleName("taxon-resolver")))
			.withOdsHasIdentifiers(List.of(new Identifier().withId("https://doi.org/10.5281/zenodo.14380476")
				.withType("ods:Identifier")
				.withDctermsType(DctermsType.DOI)
				.withDctermsTitle("DOI")
				.withOdsIsPartOfLabel(false)
				.withOdsGupriLevel(GLOBALLY_UNIQUE_STABLE_PERSISTENT_RESOLVABLE_FDO_COMPLIANT)
				.withOdsIdentifierStatus(OdsIdentifierStatus.PREFERRED)
				.withDctermsIdentifier("https://doi.org/10.5281/zenodo.14380476")));
	}

	private static Identification givenIdentification(Boolean verified, TaxonIdentification... taxonIdentifications) {
		return new Identification().withOdsIsVerifiedIdentification(verified)
			.withOdsHasTaxonIdentifications(List.of(taxonIdentifications));
	}

	private static TaxonIdentification givenAaBrevis() {
		return new TaxonIdentification().withDwcScientificName("Aa brevis").withDwcOrder("Asparagales");
	}

	private static DigitalSpecimenEvent givenEventWithIdentifications(Identification... identifications) {
		var event = givenDigitalSpecimenEvent();
		event.digitalSpecimenWrapper().attributes().setOdsHasIdentifications(new ArrayList<>(List.of(identifications)));
		return event;
	}

	private DigitalSpecimen capturedSpecimen() {
		then(publisherService).should().sendMessage(eventCaptor.capture());
		return eventCaptor.getValue().digitalSpecimenWrapper().attributes();
	}

	@BeforeEach
	void setup() {
		service = new DigitalSpecimenMatchingService(client, new NameParserRust(), publisherService,
				new ApplicationProperties());
		Clock clock = Clock.fixed(DATE, ZoneOffset.UTC);
		Instant instant = Instant.now(clock);
		mockedInstant = mockStatic(Instant.class);
		mockedInstant.when(Instant::now).thenReturn(instant);
		mockedClock = mockStatic(Clock.class);
		mockedClock.when(Clock::systemUTC).thenReturn(clock);
	}

	@AfterEach
	void destroy() {
		mockedInstant.close();
		mockedClock.close();
	}

	@Test
	void testHandleMessage() {
		// Given
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch()));

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent()));

		// Then
		then(publisherService).should().sendMessage(givenDigitalSpecimenEvent(expectedDigitalSpecimen()));
	}

	@Test
	void testHandleMessageQuery() {
		// Given
		var taxonIdentification = new TaxonIdentification().withDwcScientificName("Myrosmodes brevis")
			.withDwcScientificNameAuthorship("(Schltr.) Garay")
			.withDwcGenericName("Myrosmodes")
			.withDwcSpecificEpithet("brevis")
			.withDwcInfraspecificEpithet("alba")
			.withDwcTaxonRank("subsp.")
			.withDwcKingdom("Plantae")
			.withDwcPhylum("Tracheophyta")
			.withDwcClass("Liliopsida")
			.withDwcOrder("Asparagales")
			.withDwcFamily("Orchidaceae")
			.withDwcGenus("Myrosmodes")
			.withDwcSubgenus("Myrosmodes");
		var event = givenDigitalSpecimenEvent(
				givenDigitalSpecimen(OdsTopicDiscipline.BOTANY, "PreservedSpecimen", taxonIdentification));
		var expectedQuery = NameUsageQuery.builder()
			.scientificName("Myrosmodes brevis")
			.authorship("(Schltr.) Garay")
			.genericName("Myrosmodes")
			.specificEpithet("brevis")
			.infraSpecificEpithet("alba")
			.rank(Rank.SUBSPECIES)
			.classification(new ClassificationQuery("Plantae", "Tracheophyta", "Liliopsida", "Asparagales", null,
					"Orchidaceae", null, null, null, "Myrosmodes", "Myrosmodes", null))
			.strict(false)
			.verbose(false)
			.build();
		given(client.getNameMatches(List.of(expectedQuery))).willReturn(List.of(givenNoMatch()));

		// When
		service.handleMessages(List.of(event));

		// Then
		then(client).should().getNameMatches(List.of(expectedQuery));
	}

	@Test
	void testHandleMessageAcceptedNameUsageFallback() {
		// Given
		var taxonIdentification = new TaxonIdentification().withDwcScientificName("")
			.withDwcAcceptedNameUsage("Aa brevis")
			.withDwcOrder("Asparagales");
		var event = givenDigitalSpecimenEvent(
				givenDigitalSpecimen(OdsTopicDiscipline.BOTANY, "PreservedSpecimen", taxonIdentification));
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNoMatch()));

		// When
		service.handleMessages(List.of(event));

		// Then
		then(client).should().getNameMatches(List.of(AA_BREVIS_QUERY));
	}

	@ParameterizedTest
	@EnumSource(value = OdsTopicDiscipline.class, names = { "ASTROGEOLOGY", "GEOLOGY", "OTHER_GEODIVERSITY" })
	void testHandleGeoDiversityMessage(OdsTopicDiscipline topicDiscipline) {
		// Given
		var messages = List.of(givenDigitalSpecimenEvent(topicDiscipline));

		// When
		service.handleMessages(messages);

		// Then
		then(client).shouldHaveNoInteractions();
		then(publisherService).should().sendMessage(givenDigitalSpecimenEvent(topicDiscipline));
	}

	@Test
	void testHandleMessageNoMatch() {
		// Given
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNoMatch()));
		var expected = givenDigitalSpecimen(OdsTopicDiscipline.UNCLASSIFIED);

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent()));

		// Then
		then(publisherService).should().sendMessage(givenDigitalSpecimenEvent(expected));
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = { " ", "\t" })
	void testHandleMessageWithoutName(String name) {
		// Given
		var taxonIdentification = new TaxonIdentification().withDwcScientificName(name).withDwcAcceptedNameUsage(name);
		var specimen = givenDigitalSpecimen(OdsTopicDiscipline.BOTANY, "PreservedSpecimen", taxonIdentification);

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent(specimen)));

		// Then
		then(client).shouldHaveNoInteractions();
		assertThat(capturedSpecimen().getOdsHasIdentifications()).singleElement()
			.extracting(Identification::getOdsIsVerifiedIdentification)
			.isNull();
	}

	@Test
	void testHandleMessageMultipleIdentifications() {
		// Given
		var event = givenDigitalSpecimenEvent();
		event.digitalSpecimenWrapper()
			.attributes()
			.setOdsHasIdentifications(new ArrayList<>(List.of(
					new Identification().withOdsHasTaxonIdentifications(List
						.of(new TaxonIdentification().withDwcScientificName("Aa brevis").withDwcOrder("Asparagales"))),
					new Identification().withOdsHasTaxonIdentifications(List.of(
							new TaxonIdentification().withDwcScientificName("Aa brevis").withDwcOrder("Asparagales"),
							new TaxonIdentification().withDwcScientificName("Aa brevis")
								.withDwcOrder("Asparagales"))))));
		var queries = Collections.nCopies(3, AA_BREVIS_QUERY);
		given(client.getNameMatches(queries)).willReturn(Collections.nCopies(3, givenNameUsageMatch()));

		// When
		service.handleMessages(List.of(event));

		// Then
		var result = capturedSpecimen();
		assertThat(result.getOdsHasEntityRelationships()).containsExactly(expectedEntityRelationship());
		var identifications = result.getOdsHasIdentifications();
		assertThat(identifications).hasSize(4);
		assertThat(identifications.get(2).getOdsHasTaxonIdentifications())
			.containsExactly(expectedColTaxonIdentification());
		assertThat(identifications.get(3).getOdsHasTaxonIdentifications())
			.containsExactly(expectedColTaxonIdentification(), expectedColTaxonIdentification());
		assertThat(identifications).extracting(Identification::getOdsIsVerifiedIdentification).containsOnlyNulls();
	}

	@Test
	void testHandleMessageExistingColId() {
		// Given
		var existingRelationship = new EntityRelationship().withDwcRelationshipOfResource("hasCOLID")
			.withDwcRelatedResourceID(ACCEPTED_COL_ID);
		var specimen = givenDigitalSpecimen(OdsTopicDiscipline.BOTANY);
		specimen.setOdsHasEntityRelationships(new ArrayList<>(List.of(existingRelationship)));
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch()));

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent(specimen)));

		// Then
		var result = capturedSpecimen();
		assertThat(result.getOdsHasEntityRelationships()).containsExactly(existingRelationship);
		assertThat(
				result.getOdsHasIdentifications().getLast().getOdsHasTaxonIdentifications().getFirst().getDwcTaxonID())
			.isEqualTo(COL_URI + ACCEPTED_COL_ID);
	}

	@Test
	void testHandleMessageWithoutAcceptedUsage() {
		// Given
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY)))
			.willReturn(List.of(givenNameUsageMatch(null, "Plantae")));

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent()));

		// Then
		var result = capturedSpecimen();
		var taxonIdentification = result.getOdsHasIdentifications()
			.getLast()
			.getOdsHasTaxonIdentifications()
			.getFirst();
		assertThat(taxonIdentification.getDwcTaxonID()).isEqualTo(COL_URI + MATCHED_COL_ID);
		assertThat(taxonIdentification.getDwcScientificName()).isEqualTo("Aa brevis Schltr.");
		assertThat(taxonIdentification.getDwcTaxonomicStatus()).isEqualTo("SYNONYM");
		assertThat(result.getOdsHasEntityRelationships()).singleElement()
			.extracting(EntityRelationship::getDwcRelatedResourceID)
			.isEqualTo(MATCHED_COL_ID);
	}

	@Test
	void testHandleMessagesSplitsLargeBatches() {
		// Given
		var events = new ArrayList<DigitalSpecimenEvent>();
		for (int i = 0; i < 1001; i++) {
			events.add(givenDigitalSpecimenEvent());
		}
		given(client.getNameMatches(anyList())).willAnswer(invocation -> {
			List<NameUsageQuery> queries = invocation.getArgument(0);
			return Collections.nCopies(queries.size(), givenNameUsageMatch());
		});

		// When
		service.handleMessages(events);

		// Then
		then(client).should(times(2)).getNameMatches(queryCaptor.capture());
		assertThat(queryCaptor.getAllValues()).extracting(List::size).containsExactly(1000, 1);
		then(publisherService).should(times(1001)).sendMessage(eventCaptor.capture());
		assertThat(eventCaptor.getAllValues())
			.allSatisfy(event -> assertThat(event.digitalSpecimenWrapper().attributes().getOdsHasEntityRelationships())
				.hasSize(1));
	}

	@Test
	void testHandleMessagesWrongNumberOfResults() {
		// Given
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of());
		var events = List.of(givenDigitalSpecimenEvent());

		// When / Then
		assertThrows(IllegalStateException.class, () -> service.handleMessages(events));
		then(publisherService).shouldHaveNoInteractions();
	}

	@ParameterizedTest
	@MethodSource("publishedInYearCases")
	void testPublishedInYear(String acceptedName, String authorship, String expectedYear) {
		// Given
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY)))
			.willReturn(List.of(givenNameUsageMatch(givenAcceptedUsage(acceptedName, authorship), "Plantae")));

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent()));

		// Then
		var taxonIdentification = capturedSpecimen().getOdsHasIdentifications()
			.getLast()
			.getOdsHasTaxonIdentifications()
			.getFirst();
		assertThat(taxonIdentification.getDwcNamePublishedInYear()).isEqualTo(expectedYear);
	}

	@ParameterizedTest
	@MethodSource("topicDisciplineCases")
	void testTopicDiscipline(String basisOfRecord, String kingdom, OdsTopicDiscipline expected) {
		// Given
		var specimen = givenDigitalSpecimen(OdsTopicDiscipline.BOTANY, basisOfRecord,
				new TaxonIdentification().withDwcScientificName("Aa brevis").withDwcOrder("Asparagales"));
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch(
				givenAcceptedUsage("Myrosmodes brevis (Schltr.) Garay", "(Schltr.) Garay"), kingdom)));

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent(specimen)));

		// Then
		then(publisherService).should().sendMessage(eventCaptor.capture());
		assertThat(eventCaptor.getValue().digitalSpecimenWrapper().attributes().getOdsTopicDiscipline())
			.isEqualTo(expected);
	}

	static Stream<Arguments> preferredFlagCases() {
		return Stream.of(arguments(null, false, true, "Myrosmodes brevis (Schltr.) Garay"),
				arguments(true, false, true, "Myrosmodes brevis (Schltr.) Garay"),
				arguments(false, false, false, "Aa brevis"));
	}

	@ParameterizedTest
	@MethodSource("preferredFlagCases")
	void testPreferredFlagSingleIdentification(Boolean sourceVerified, Boolean expectedSourceVerified,
			Boolean expectedColVerified, String expectedSpecimenName) {
		// Given
		var event = givenEventWithIdentifications(givenIdentification(sourceVerified, givenAaBrevis()));
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch()));

		// When
		service.handleMessages(List.of(event));

		// Then
		var result = capturedSpecimen();
		assertThat(result.getOdsHasIdentifications()).extracting(Identification::getOdsIsVerifiedIdentification)
			.containsExactly(expectedSourceVerified, expectedColVerified);
		assertThat(result.getOdsSpecimenName()).isEqualTo(expectedSpecimenName);
	}

	@Test
	void testPreferredFlagOnlyMovesFromPreferredIdentification() {
		// Given
		var event = givenEventWithIdentifications(givenIdentification(true, givenAaBrevis()),
				givenIdentification(false, givenAaBrevis()));
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY, AA_BREVIS_QUERY)))
			.willReturn(List.of(givenNameUsageMatch(), givenNameUsageMatch()));

		// When
		service.handleMessages(List.of(event));

		// Then
		var result = capturedSpecimen();
		assertThat(result.getOdsHasIdentifications()).extracting(Identification::getOdsIsVerifiedIdentification)
			.containsExactly(false, false, true, false);
		assertThat(result.getOdsSpecimenName()).isEqualTo("Myrosmodes brevis (Schltr.) Garay");
	}

	@Test
	void testMixedBatchMatchesTheRightSpecimen() {
		// Given
		var geologyEvent = givenDigitalSpecimenEvent(OdsTopicDiscipline.GEOLOGY);
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch()));

		// When
		service.handleMessages(List.of(geologyEvent, givenDigitalSpecimenEvent()));

		// Then
		then(publisherService).should(times(2)).sendMessage(eventCaptor.capture());
		assertThat(eventCaptor.getAllValues()).containsExactly(givenDigitalSpecimenEvent(OdsTopicDiscipline.GEOLOGY),
				givenDigitalSpecimenEvent(expectedDigitalSpecimen()));
	}

	@ParameterizedTest
	@EnumSource(value = MatchType.class, names = { "HIGHERRANK", "CANONICAL", "AMBIGUOUS" })
	void testNoConfidentMatch(MatchType matchType) {
		// Given
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch(matchType)));

		// When
		service.handleMessages(List.of(givenDigitalSpecimenEvent()));

		// Then
		var result = capturedSpecimen();
		assertThat(result.getOdsHasIdentifications()).singleElement()
			.isEqualTo(givenIdentification(null, givenAaBrevis()));
		assertThat(result.getOdsHasEntityRelationships()).isEmpty();
	}

	@Test
	void testOneUnconfidentTaxonSkipsIdentification() {
		// Given
		var event = givenEventWithIdentifications(givenIdentification(null, givenAaBrevis(), givenAaBrevis()));
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY, AA_BREVIS_QUERY)))
			.willReturn(List.of(givenNameUsageMatch(), givenNameUsageMatch(MatchType.HIGHERRANK)));

		// When
		service.handleMessages(List.of(event));

		// Then
		var result = capturedSpecimen();
		assertThat(result.getOdsHasIdentifications()).hasSize(1);
		assertThat(result.getOdsHasEntityRelationships()).isEmpty();
	}

	@Test
	void testOneNamelessTaxonSkipsIdentification() {
		// Given
		var event = givenEventWithIdentifications(
				givenIdentification(null, givenAaBrevis(), new TaxonIdentification().withDwcOrder("Asparagales")));

		// When
		service.handleMessages(List.of(event));

		// Then
		then(client).shouldHaveNoInteractions();
		assertThat(capturedSpecimen().getOdsHasIdentifications()).hasSize(1);
	}

	@Test
	void testColIdentificationIsNotMatchedAgain() {
		// Given
		// a specimen that already has a source and a COL identification
		var event = givenEventWithIdentifications(givenIdentification(false, givenAaBrevis()),
				givenIdentification(true, givenAaBrevis().withDwcTaxonID(COL_URI + ACCEPTED_COL_ID)));

		// When
		service.handleMessages(List.of(event));

		// Then
		then(client).shouldHaveNoInteractions();
		assertThat(capturedSpecimen().getOdsHasIdentifications()).containsExactly(
				givenIdentification(false, givenAaBrevis()),
				givenIdentification(true, givenAaBrevis().withDwcTaxonID(COL_URI + ACCEPTED_COL_ID)));
	}

	@Test
	void testColIdentificationCopiesSourceAttributes() {
		// Given
		var sourceAgent = new Agent().withSchemaName("A. Collector");
		var citation = new Citation().withDctermsTitle("Flora of Ecuador");
		var source = givenIdentification(null, givenAaBrevis()).withId("identification-1")
			.withType("ods:Identification")
			.withDwcIdentificationID("ID-1")
			.withOdsIdentificationType(Identification.OdsIdentificationType.TAXON_IDENTIFICATION)
			.withDwcTypeStatus("holotype")
			.withDwcVerbatimIdentification("Aa brevis Schltr.")
			.withDwcDateIdentified("1920-05-01")
			.withDwcIdentificationRemarks("Det. by hand")
			.withDwcIdentificationQualifier("cf.")
			.withOdsHasAgents(new ArrayList<>(List.of(sourceAgent)))
			.withOdsHasCitations(new ArrayList<>(List.of(citation)));
		var event = givenEventWithIdentifications(source);
		given(client.getNameMatches(List.of(AA_BREVIS_QUERY))).willReturn(List.of(givenNameUsageMatch()));
		var expectedCol = new Identification().withId("identification-1")
				.withType("ods:Identification")
				.withDwcIdentificationID("ID-1")
				.withOdsIdentificationType(Identification.OdsIdentificationType.TAXON_IDENTIFICATION)
				.withDwcTypeStatus("holotype")
				.withDwcVerbatimIdentification("Aa brevis Schltr.")
				.withDwcDateIdentified("1920-05-01")
				.withDwcIdentificationRemarks("Det. by hand")
				.withDwcIdentificationQualifier("cf.")
				.withOdsIsVerifiedIdentification(true)
				.withOdsHasAgents(List.of(sourceAgent, expectedAgent()))
				.withOdsHasCitations(List.of(citation))
				.withOdsHasTaxonIdentifications(List.of(expectedColTaxonIdentification()));

		// When
		service.handleMessages(List.of(event));

		// Then
		var identifications = capturedSpecimen().getOdsHasIdentifications();
		assertThat(identifications).hasSize(2);
		assertThat(identifications.getLast()).isEqualTo(expectedCol);
		assertThat(identifications.getFirst().getOdsHasTaxonIdentifications()).containsExactly(givenAaBrevis());
		assertThat(identifications.getFirst().getOdsHasAgents()).containsExactly(sourceAgent);
	}

	@ParameterizedTest
	@CsvSource({ "SPECIES, SPECIES", "species, SPECIES", "' Species ', SPECIES", "sp., SPECIES", "subsp., SUBSPECIES",
			"var., VARIETY", "f., FORM", "infraspecific name, INFRASPECIFIC_NAME", "SECTION, SECTION_BOTANY",
			"SUBSECTION, SUBSECTION_BOTANY", "SERIES, SERIES_BOTANY", "SUBSERIES, SUBSERIES_BOTANY",
			"unranked, UNRANKED", "soort,", "xyz," })
	void testParseRank(String value, Rank expected) {
		// When
		var result = DigitalSpecimenMatchingService.parseRank(value);

		// Then
		assertThat(result).isEqualTo(expected);
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = { " " })
	void testParseRankBlank(String value) {
		// When
		var result = DigitalSpecimenMatchingService.parseRank(value);

		// Then
		assertThat(result).isNull();
	}

}
