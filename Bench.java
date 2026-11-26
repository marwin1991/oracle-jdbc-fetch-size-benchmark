import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/// Measures how the Oracle JDBC fetch size affects round trips and query time.
///
/// Usage: java -cp ojdbc.jar Bench.java <jdbc-url> <network-label> <output-csv>
/// Every case runs one PreparedStatement three times in a row (executions 1-3),
/// so the round trips show whether adaptive tuning carries over to later executions.
public class Bench {

	static final String USER = "system";
	static final String PASSWORD = System.getenv().getOrDefault( "ORACLE_PASSWORD", "bench" );
	static final int[] ROW_COUNTS = { 5, 50, 300, 5_000, 50_000 };
	static final int EXECUTIONS = 3;

	record Mode(String name, String connectionProperty, String connectionValue, int statementFetchSize) {
	}

	static final List<Mode> MODES = List.of(
			new Mode( "default (driver decides)", null, null, 0 ),
			new Mode( "setFetchSize(100)", null, null, 100 ),
			new Mode( "setFetchSize(500)", null, null, 500 ),
			new Mode( "defaultRowPrefetch=500", "defaultRowPrefetch", "500", 0 ),
			new Mode( "fetchSizeTuning=0 (fixed 10)", "oracle.jdbc.fetchSizeTuning", "0", 0 )
	);

	public static void main(String[] args) throws Exception {
		String url = args[0];
		String network = args[1];
		String output = args[2];
		String driver;
		try ( Connection connection = connect( url, null ) ) {
			driver = connection.getMetaData().getDriverVersion();
			prepareTables( connection );
		}
		List<String> lines = new ArrayList<>();
		lines.add( "driver,network,row_width,rows,mode,roundtrips_exec1,roundtrips_exec2,roundtrips_exec3,median_ms_per_exec" );
		for ( String table : List.of( "narrow", "wide" ) ) {
			for ( int rows : ROW_COUNTS ) {
				for ( Mode mode : MODES ) {
					String line = String.join( ",", driver, network, table, String.valueOf( rows ), mode.name(),
							measure( url, table, rows, mode ) );
					System.out.println( line );
					lines.add( line );
				}
			}
		}
		java.nio.file.Files.write( java.nio.file.Path.of( output ), lines );
	}

	static Connection connect(String url, Mode mode) throws SQLException {
		Properties properties = new Properties();
		properties.setProperty( "user", USER );
		properties.setProperty( "password", PASSWORD );
		// rootless podman drops out-of-band breaks; irrelevant for fetching
		properties.setProperty( "oracle.net.disableOob", "true" );
		if ( mode != null && mode.connectionProperty() != null ) {
			properties.setProperty( mode.connectionProperty(), mode.connectionValue() );
		}
		return DriverManager.getConnection( url, properties );
	}

	static void prepareTables(Connection connection) throws SQLException {
		int maxRows = Arrays.stream( ROW_COUNTS ).max().orElseThrow();
		try ( Statement statement = connection.createStatement() ) {
			for ( String[] table : new String[][] { { "narrow", "20" }, { "wide", "500" } } ) {
				try ( ResultSet rs = statement.executeQuery(
						"select count(*) from user_tables where table_name = 'BENCH_" + table[0].toUpperCase() + "'" ) ) {
					rs.next();
					if ( rs.getInt( 1 ) == 1 ) {
						continue;
					}
				}
				statement.execute( "create table bench_" + table[0] + " (id number primary key, pad varchar2(" + table[1] + "))" );
				statement.execute( "insert into bench_" + table[0]
						+ " select level, rpad('x', " + table[1] + ", 'x') from dual connect by level <= " + maxRows );
			}
		}
	}

	/// Returns "rt1,rt2,rt3,median_ms": round trips of each of the three executions
	/// (from the last run) and the median time of one execution over all measured runs.
	static String measure(String url, String table, int rows, Mode mode) throws SQLException {
		int warmups = rows >= 50_000 ? 1 : 2;
		int runs = rows >= 50_000 ? 3 : 7;
		List<Double> millis = new ArrayList<>();
		long[] roundTrips = new long[EXECUTIONS];
		try ( Connection connection = connect( url, mode ) ) {
			// reading the statistic costs round trips itself; subtract them from every measurement
			long first = roundTripStat( connection );
			long statOverhead = roundTripStat( connection ) - first;
			for ( int run = 0; run < warmups + runs; run++ ) {
				try ( PreparedStatement statement = connection.prepareStatement(
						"select id, pad from bench_" + table + " where id <= ? order by id" ) ) {
					if ( mode.statementFetchSize() > 0 ) {
						statement.setFetchSize( mode.statementFetchSize() );
					}
					statement.setInt( 1, rows );
					for ( int execution = 0; execution < EXECUTIONS; execution++ ) {
						long before = roundTripStat( connection );
						long start = System.nanoTime();
						int read = 0;
						try ( ResultSet rs = statement.executeQuery() ) {
							while ( rs.next() ) {
								rs.getString( 2 );
								read++;
							}
						}
						long elapsed = System.nanoTime() - start;
						long after = roundTripStat( connection );
						if ( read != rows ) {
							throw new IllegalStateException( "read " + read + " rows, expected " + rows );
						}
						if ( run >= warmups ) {
							millis.add( elapsed / 1_000_000.0 );
							roundTrips[execution] = after - before - statOverhead;
						}
					}
				}
			}
		}
		millis.sort( null );
		return roundTrips[0] + "," + roundTrips[1] + "," + roundTrips[2] + ","
				+ String.format( java.util.Locale.ROOT, "%.2f", millis.get( millis.size() / 2 ) );
	}

	static long roundTripStat(Connection connection) throws SQLException {
		try ( Statement statement = connection.createStatement();
				ResultSet rs = statement.executeQuery(
						"select m.value from v$mystat m join v$statname n on n.statistic# = m.statistic#"
								+ " where n.name = 'SQL*Net roundtrips to/from client'" ) ) {
			rs.next();
			return rs.getLong( 1 );
		}
	}
}
