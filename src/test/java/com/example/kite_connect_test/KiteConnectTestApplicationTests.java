package com.example.kite_connect_test;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {"kite.api.key=test-key", "kite.api.secret=test-secret"})
class KiteConnectTestApplicationTests {

	@Test
	void contextLoads() {
	}

}
