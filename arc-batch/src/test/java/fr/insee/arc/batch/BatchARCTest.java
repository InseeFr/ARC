package fr.insee.arc.batch;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import fr.insee.arc.batch.dao.BatchArcDao;
import fr.insee.arc.core.dataobjects.ViewEnum;
import fr.insee.arc.core.service.p1reception.provider.DirectoryPath;
import fr.insee.arc.utils.exception.ArcException;
import fr.insee.arc.utils.exception.ArcExceptionMessage;
import fr.insee.arc.utils.minio.S3Template;
import fr.insee.arc.utils.query.InitializeQueryTest;
import fr.insee.arc.utils.query.TestDatabase;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

class BatchARCTest extends InitializeQueryTest {

	@Test
	void idleVolatileBatchReturnsBeforeStartingExecutors(@TempDir Path directory) throws Exception {
		String sandbox = "arc_idle_batch";
		String entrepot = "TEST";
		//liste des opérations kubernetes demandées par le batch
		List<String> kubernetesMethods = new ArrayList<>();
		try (EmbeddedPostgres database = EmbeddedPostgres.start();
				Connection connection = database.getPostgresDatabase().getConnection()) {
			buildProperties(directory.toString(), new Connection[] {connection});

			String entrepots = ViewEnum.IHM_ENTREPOT.getFullName();
			String pilotage = ViewEnum.PILOTAGE_FICHIER.getFullName(sandbox);
			String pilotageBatch = ViewEnum.PILOTAGE_BATCH.getFullName(sandbox);
			u.executeRequest(connection, "CREATE SCHEMA arc; CREATE SCHEMA " + sandbox
					+ "; CREATE TABLE " + entrepots + " (id_entrepot text, ordre_priorite int)"
					+ "; CREATE TABLE " + pilotage + " (etape int, etat_traitement text[], client text[], to_delete text)"
					+ "; CREATE TABLE " + pilotageBatch + " (last_init text, operation text)"
					+ "; INSERT INTO " + entrepots + " VALUES ('" + entrepot + "', 1)"
					+ "; INSERT INTO " + pilotageBatch + " VALUES ('2099-01-01:22', 'O')");

			BatchARC mockBatchArc = new BatchARC() {
				@Override
				void deleteExecutorResources() {
					kubernetesMethods.add("delete");
				}

			};
			ReflectionTestUtils.setField(mockBatchArc, "dao", new BatchArcDao(connection));
			ReflectionTestUtils.setField(mockBatchArc, "envExecution", sandbox);
			ReflectionTestUtils.setField(mockBatchArc, "repertoire", directory.toString());
			ReflectionTestUtils.setField(mockBatchArc, "volatileOn", true);

			// Fichier ENCOURS dans le pilotage
			u.executeRequest(connection, "INSERT INTO " + pilotage
					+ " VALUES (1, '{ENCOURS}', NULL, NULL)");

			assertFalse(mockBatchArc.finishIfNoWorkVolatileBatch());
			assertTrue(kubernetesMethods.isEmpty());

			u.executeRequest(connection, "TRUNCATE " + pilotage);

			Path input = Path.of(DirectoryPath.directoryReceptionEntrepot(directory.toString(), sandbox, entrepot));
			//repertoire absent
			assertInstanceOf(NoSuchFileException.class,
					assertThrows(ArcException.class, mockBatchArc::finishIfNoWorkVolatileBatch).getCause());
			assertTrue(kubernetesMethods.isEmpty());

			//repertoire vide
			Files.createDirectories(input);
			assertTrue(mockBatchArc.finishIfNoWorkVolatileBatch());

			assertEquals(List.of("delete"), kubernetesMethods);
			assertEquals(0, u.getInt(connection, "SELECT count(*) FROM " + pilotage));

			S3Template mockS3WithInput = new S3Template("", "", "", "", "") {
				@Override
				public List<String> listObjectsInDirectory(String path) {
					assertEquals(DirectoryPath.s3ReceptionEntrepot(sandbox, entrepot), path);
					return List.of(path + "/source.csv");
				}
			};
			// fichier s3
			assertTrue(mockBatchArc.hasWorkForVolatileBatch(mockS3WithInput));

			S3Template mockS3Unavailable = new S3Template("", "", "", "", "") {
				@Override
				public List<String> listObjectsInDirectory(String path) throws ArcException {
					throw new ArcException(ArcExceptionMessage.FILE_READ_FAILED, path);
				}
			};
			//s3 indisponible
			assertThrows(ArcException.class, () -> mockBatchArc.hasWorkForVolatileBatch(mockS3Unavailable));

			Path localInput = Files.createFile(input.resolve("source.csv"));

			//fichier local et s3 indisponible
			assertFalse(mockBatchArc.finishIfNoWorkVolatileBatch());
			assertTrue(mockBatchArc.hasWorkForVolatileBatch(mockS3Unavailable));
			Files.delete(localInput);

			//init à faire
			u.executeRequest(connection, "UPDATE " + pilotageBatch + " SET last_init = '2000-01-01:22'");
			assertTrue(mockBatchArc.hasWorkForVolatileBatch(mockS3Unavailable));
		} finally {
			buildPropertiesWithoutScalability("tmp");
		}
	}

	@Test
	void waitDatabaseNodsToPopUpTestTimeOut() throws SQLException {

		List<String> kubernetesMethods = new ArrayList<>();

		//eviter d'avoir le lancement des requêtes delete ressource dans le catch de waitDatabaseNodsToPopUp
		BatchARC mockBatchArc = new BatchARC() {
			@Override
			void deleteExecutorResources() {
				kubernetesMethods.add("delete");
			}
		};

		mockBatchArc.setWaitExecutorTimerInMS(2000);

		e1 = new TestDatabase().testConnection;
		e2 = new TestDatabase().testConnection;
		buildProperties("tmp", new Connection[] {c, e1, e2});

		// it should succeed
		assertDoesNotThrow(mockBatchArc::waitDatabaseNodsToPopUp);
		assertTrue(kubernetesMethods.isEmpty());
		// computing a false uri for the nod 2
		String uri=u.getProperties().getDatabaseUrl();
		String[] tokens = uri.split(",");
		String falseUri =  tokens[0] +"," + tokens[1] + "," + tokens[2].replace("/postgres","/unknown");

		try {
			// falseuri is used as database uri of nod 2, it should timeout
			u.getProperties().setDatabaseUrl(falseUri);

			// A timeout must occur and executor resources must be deleted
			ArcException timeout = assertThrows(ArcException.class, mockBatchArc::waitDatabaseNodsToPopUp);

			assertEquals(ArcExceptionMessage.DATABASE_TIMEOUT, timeout.getError());
			assertEquals(List.of("delete"), kubernetesMethods);

		} finally {
			u.getProperties().setDatabaseUrl(uri);
		}
	}
	
	
}
