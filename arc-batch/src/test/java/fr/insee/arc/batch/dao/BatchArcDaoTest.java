package fr.insee.arc.batch.dao;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fr.insee.arc.core.dataobjects.ViewEnum;
import fr.insee.arc.core.service.global.bo.ArcDateFormat;
import fr.insee.arc.utils.exception.ArcException;
import fr.insee.arc.utils.query.InitializeQueryTest;

public class BatchArcDaoTest extends InitializeQueryTest {

	private String sandbox = "arc_bas1";
	private String tablePilotageBatch=ViewEnum.PILOTAGE_BATCH.getFullName(sandbox);
	private String tablePilotageFichier = ViewEnum.PILOTAGE_FICHIER.getFullName(sandbox);
	
	@BeforeEach
	public void initDatabaseBeforeTest() throws SQLException, ArcException {
		buildPropertiesWithoutScalability("tmp");

		u.executeRequest(c, "DROP SCHEMA IF EXISTS arc_bas1 CASCADE");
		u.executeRequest(c, "CREATE SCHEMA arc_bas1");

		
		u.executeRequest(c, "DROP TABLE IF EXISTS " + tablePilotageBatch);
		u.executeRequest(c, "CREATE TABLE " + tablePilotageBatch + " (last_init text, operation text)");
		u.executeRequest(c, "INSERT INTO " + tablePilotageBatch + " select '2024-01-01:22','O'");
		
	}

	

	@AfterEach
	public void cleanDatabaseAfterTest() throws SQLException, ArcException {
		// clear
		u.executeRequest(c, "DROP SCHEMA IF EXISTS arc_bas1 CASCADE;");
		u.executeRequest(c, "DISCARD TEMP;");
	}
	
	
	@Test
	/**
	 * Test the time of the next initialisation phase in batch
	 * @throws ArcException
	 * @throws ParseException
	 */
	public void BatchActiveTest() throws ArcException, ParseException {
		BatchArcDao dao = new BatchArcDao(c);
		assertTrue(dao.execQueryIsProductionOn(sandbox, true));

		u.executeRequest(c, "UPDATE "+ tablePilotageBatch + " set operation = 'N'");
		assertFalse(dao.execQueryIsProductionOn(sandbox, true));

		u.executeRequest(c, "UPDATE "+ tablePilotageBatch + " set operation = 'O'");
		assertTrue(dao.execQueryIsProductionOn(sandbox, true));
		
		u.executeRequest(c, "UPDATE "+ tablePilotageBatch + " set operation = 'O-'");
		assertTrue(dao.execQueryIsProductionOn(sandbox, true));
		
		u.executeRequest(c, "UPDATE "+ tablePilotageBatch + " set operation = 'NR'");
		assertFalse(dao.execQueryIsProductionOn(sandbox, true));

	}
	
	
	@Test
	/**
	 * Test the time of the next initialisation phase in batch
	 * @throws ArcException
	 * @throws ParseException
	 */
	public void initialisationTimerTest() throws ArcException, ParseException {
		
		
		BatchArcDao dao = new BatchArcDao(c);

		// retrieve the next initialisation timestamp
		String nextInitialisationTimestamp = dao.execQueryNextInitialisationTimestamp(sandbox);
		assertEquals("2024-01-01:22", nextInitialisationTimestamp);
		
		// adding 7 days the current_date and setting the hour of initialisation to 15
		dao.execUpdateLastInitialisationTimestamp(sandbox, 7 , 15);
		// getting new timestamp
		nextInitialisationTimestamp = dao.execQueryNextInitialisationTimestamp(sandbox);
		Date dnextInitialize = new SimpleDateFormat(ArcDateFormat.DATE_HOUR_FORMAT_CONVERSION.getApplicationFormat())
				.parse(nextInitialisationTimestamp);
		// must be higher than current Date
		assertEquals(1, dnextInitialize.compareTo(new Date()));
		// hour must be set to 15
		assertEquals("15", nextInitialisationTimestamp.substring(nextInitialisationTimestamp.indexOf(":")+1));
		
		assertFalse(dao.isInitializationMustTrigger(sandbox));
		
		// test if batch if on
		assertTrue(dao.execQueryIsProductionOn(sandbox,true));
		
	}

	@Test
	void detectsPendingWorkBeforeVolatileReset() throws ArcException {
		u.executeRequest(c, "CREATE TABLE " + tablePilotageFichier
				+ " (etape int, etat_traitement text[], client text[], to_delete text)");

		BatchArcDao dao = new BatchArcDao(c);

		// Aucun fichier en pilotage
		assertFalse(dao.hasPendingWorkForVolatileBatch(sandbox));

		// Fichiers ne nécessitant aucun traitement
		u.executeRequest(c, "INSERT INTO " + tablePilotageFichier
				+ " VALUES (2, '{KO}', NULL, NULL),"
				+ " (2, '{OK}', '{EXPORT}', NULL),"
				+ " (2, '{OK}', '{CLIENT_A}', NULL),"
				+ " (3, '{OK}', NULL, NULL)");

		assertFalse(dao.hasPendingWorkForVolatileBatch(sandbox));

		// Fichiers à l'étape 1, quel que soit leur état
		assertPendingRow(dao, "(1, '{OK}', NULL, NULL)");
		assertPendingRow(dao, "(1, '{ENCOURS}', NULL, NULL)");
		assertPendingRow(dao, "(1, '{KO}', NULL, NULL)");

		// Données non exportées
		assertPendingRow(dao, "(2, '{OK}', NULL, NULL)");

		// Opérations demandées
		assertPendingRow(dao, "(2, '{KO}', NULL, 'R')");
		assertPendingRow(dao, "(2, '{KO}', NULL, 'RA')");
		assertPendingRow(dao, "(2, '{KO}', NULL, '1')");
		assertPendingRow(dao, "(2, '{KO}', NULL, 'X')");

		// Erreur SQL
		u.executeRequest(c, "DROP TABLE " + tablePilotageFichier);

		assertThrows(ArcException.class,
				() -> dao.hasPendingWorkForVolatileBatch(sandbox));
	}

	private void assertPendingRow(BatchArcDao dao, String row) throws ArcException {
		u.executeRequest(c, "TRUNCATE " + tablePilotageFichier);
		u.executeRequest(c, "INSERT INTO " + tablePilotageFichier + " VALUES " + row);
		assertTrue(dao.hasPendingWorkForVolatileBatch(sandbox), row);
	}

}
