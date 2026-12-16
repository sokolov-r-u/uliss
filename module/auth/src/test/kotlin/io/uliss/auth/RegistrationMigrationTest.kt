package io.uliss.auth

import io.uliss.auth.config.TestContainersConfiguration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("integration")
class RegistrationMigrationTest {
    @Test
    fun `verification preserves legacy identities and disabled accounts`() {
        TestContainersConfiguration().postgresContainer().use { db ->
            db.start()
            DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { connection ->
                connection.createStatement().use { sql ->
                    fun migrate(name: String) {
                        sql.execute(requireNotNull(javaClass.getResource("/db/migration/$name.sql")).readText())
                    }
                    migrate("V1__ddl_create_auth_schema")
                    migrate("V2__ddl_create_users_table")
                    migrate("V5__ddl_users_email_unique_plain")
                    val accounts = listOf("PENDING_VERIFICATION", "DISABLED", "ACTIVE").associateWith { UUID.randomUUID() }
                    accounts.forEach { (status, id) ->
                        sql.execute(
                            """insert into auth.users(id,email,password_hash,status,created_at,updated_at)
                               values ('$id','$id@example.com','hash-$id','$status',now(),now())"""
                        )
                    }
                    migrate("V9__verified_registration")
                    accounts.forEach { (status, id) ->
                        sql.executeQuery("select * from auth.users where id='$id'").use {
                            assertTrue(it.next())
                            assertEquals("hash-$id", it.getString("password_hash"))
                            assertTrue(it.getBoolean("email_verified"))
                            assertEquals(if (status == "DISABLED") status else "ACTIVE", it.getString("status"))
                        }
                    }
                }
            }
        }
    }
}
